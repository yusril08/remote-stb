package id.senja.remotestb;

import android.util.Base64;
import java.io.*;
import java.math.BigInteger;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import javax.crypto.Cipher;
import java.security.interfaces.RSAPublicKey;
import java.util.concurrent.Executors;
import java.util.concurrent.ExecutorService;

/** Minimal ADB client: shell:input keyevent fallback when remote drops. */
final class AdbClient {
    private static int cmd(String s) {
        return (s.charAt(0)) | (s.charAt(1) << 8) | (s.charAt(2) << 16) | (s.charAt(3) << 24);
    }
    private static final int CNXN = cmd("CNXN"), AUTH = cmd("AUTH"), OPEN = cmd("OPEN"),
            OKAY = cmd("OKAY"), CLSE = cmd("CLSE"), WRTE = cmd("WRTE");

    private final Identity identity;
    private final String host;
    private final ExecutorService exec = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "adb"); t.setDaemon(true); return t;
    });
    private Socket socket;
    private InputStream in;
    private OutputStream out;
    private int nextLocalId = 1;
    private int shellLocalId = 0;
    private int shellRemoteId = 0;

    interface Listener { void onAdbStatus(String s); }
    private Listener listener;
    void setListener(Listener l) { listener = l; }
    private void report(String s) { if (listener != null) listener.onAdbStatus(s); }

    AdbClient(Identity identity, String host) { this.identity = identity; this.host = host; }

    void warmUp() {
        exec.execute(() -> {
            try { ensureConnected(); }
            catch (Throwable e) {  closeQuietly(); }
        });
    }

    /** Run a shell command on the persistent shell (tap/swipe/keyevent). */
    void sendCommand(String command) {
        exec.execute(() -> {
            try {
                ensureConnected();
                ensureShell();
                writeShell(command + "\n");
            } catch (Throwable e) {
                closeQuietly();
                try { ensureConnected(); ensureShell(); writeShell(command + "\n"); }
                catch (Throwable e2) { closeQuietly(); }
            }
        });
    }

    /** Run a command and return its stdout (blocking; call off UI thread). */
    String shellOutput(String command) {
        try {
            ensureConnected();
            socket.setSoTimeout(8000);
            int localId = nextLocalId++;
            send(OPEN, localId, 0, ("exec:" + command + "\0").getBytes("UTF-8"));
            StringBuilder sb = new StringBuilder();
            while (true) {
                Packet pkt = read();
                if (pkt.cmd == WRTE) {
                    send(OKAY, localId, pkt.arg0, new byte[0]);
                    sb.append(new String(pkt.data, "UTF-8"));
                } else if (pkt.cmd == CLSE) {
                    break;
                }
            }
            return sb.toString();
        } catch (Throwable e) {
            return "";
        } finally {
            closeQuietly();
        }
    }

    interface StreamListener {
        void onData(byte[] data);
        void onClosed(String error);
    }

    private volatile boolean streamStopped;

    /** Blocking: stream H.264 from screenrecord until it ends or stopStream(). */
    void startScreenStream(StreamListener listener) {
        streamStopped = false;
        try {
            ensureConnected();
            socket.setSoTimeout(0);
            int localId = nextLocalId++;
            String cmd = "exec:screenrecord --size 1280x720 --bit-rate 1200000"
                    + " --output-format=h264 -\0";
            send(OPEN, localId, 0, cmd.getBytes("UTF-8"));
            int remoteId = 0;
            while (!streamStopped) {
                Packet p = read();
                if (p.cmd == OKAY) {
                    remoteId = p.arg0;
                } else if (p.cmd == WRTE) {
                    send(OKAY, localId, p.arg0, new byte[0]);
                    if (p.data.length > 0) listener.onData(p.data);
                } else if (p.cmd == CLSE) {
                    break;
                }
            }
            if (remoteId != 0) {
                try { send(CLSE, localId, remoteId, new byte[0]); } catch (Throwable ignored) {}
            }
            listener.onClosed(null);
        } catch (Throwable e) {
            listener.onClosed(String.valueOf(e.getMessage()));
        } finally {
            closeQuietly();
        }
    }

    void stopStream() {
        streamStopped = true;
        closeQuietly();
    }

    void sendKeyEvent(int keyCode, boolean longPress) {
        exec.execute(() -> {
            try {
                ensureConnected();
                ensureShell();
                writeShell("input keyevent " + (longPress ? "--longpress " : "") + keyCode + "\n");
            } catch (Throwable e) {
                closeQuietly();
                
                try { ensureConnected(); ensureShell(); writeShell("input keyevent " + keyCode + "\n"); }
                catch (Throwable e2) {  closeQuietly(); }
            }
        });
    }

    private void ensureConnected() throws Exception {
        if (socket != null && socket.isConnected() && !socket.isClosed()) return;
        socket = new Socket();
        socket.connect(new InetSocketAddress(host, 5555), 4000);
        socket.setSoTimeout(15000);
        in = socket.getInputStream();
        out = socket.getOutputStream();
        send(CNXN, 0x01000000, 1024 * 1024, "host::remotestb\0".getBytes("UTF-8"));
        Packet p = read();
        if (p.cmd == AUTH) {
            // ADB token is already a SHA-1 digest: sign it prehashed.
            byte[] prefix = {0x30,0x21,0x30,0x09,0x06,0x05,0x2b,0x0e,0x03,0x02,0x1a,0x05,0x00,0x04,0x14};
            byte[] digestInfo = new byte[prefix.length + p.data.length];
            System.arraycopy(prefix, 0, digestInfo, 0, prefix.length);
            System.arraycopy(p.data, 0, digestInfo, prefix.length, p.data.length);
            Cipher cipher = Cipher.getInstance("RSA/ECB/PKCS1Padding");
            cipher.init(Cipher.ENCRYPT_MODE, identity.privateKey());
            send(AUTH, 2, 0, cipher.doFinal(digestInfo));
            p = read();
            if (p.cmd == AUTH) { // not authorized yet: send public key, TV shows Allow dialog
                report("Menunggu izin debugging di TV — pilih Izinkan (centang selalu izinkan)…");
                send(AUTH, 3, 0, (encodePubKey(identity.publicKey()) + " remotestb@phone\0").getBytes("UTF-8"));
                socket.setSoTimeout(60000);
                p = read();
                socket.setSoTimeout(15000);
            }
        }
        if (p.cmd != CNXN) throw new IOException("ADB auth gagal");
    }

    private void ensureShell() throws Exception {
        if (shellLocalId != 0) return;
        shellLocalId = nextLocalId++;
        send(OPEN, shellLocalId, 0, "shell:\0".getBytes("UTF-8"));
        Packet p = read();
        if (p.cmd != OKAY) { shellLocalId = 0; throw new IOException("shell gagal dibuka"); }
        shellRemoteId = p.arg0;
        Thread reader = new Thread(() -> {
            try {
                while (true) {
                    Packet q = read();
                    if (q.cmd == WRTE) send(OKAY, shellLocalId, q.arg0, new byte[0]);
                    else if (q.cmd == CLSE) break;
                }
            } catch (Throwable ignored) {}
            shellLocalId = 0;
            closeQuietly();
        }, "adb-shell-reader");
        reader.setDaemon(true);
        reader.start();
    }

    private void writeShell(String text) throws Exception {
        send(WRTE, shellLocalId, shellRemoteId, text.getBytes("UTF-8"));
    }

    private void shell(String command) throws Exception {
        int localId = nextLocalId++;
        send(OPEN, localId, 0, ("exec:" + command + "\0").getBytes("UTF-8"));
        int remoteId = 0;
        while (true) {
            Packet p = read();
            if (p.cmd == OKAY) { remoteId = p.arg0; }
            else if (p.cmd == WRTE) { send(OKAY, localId, p.arg0, new byte[0]); }
            else if (p.cmd == CLSE) {
                if (remoteId != 0) send(CLSE, localId, remoteId, new byte[0]);
                return;
            } else return;
        }
    }

    private static class Packet { int cmd, arg0, arg1; byte[] data; }

    private void send(int c, int a0, int a1, byte[] data) throws Exception {
        int sum = 0;
        for (byte b : data) sum += b & 0xff;
        ByteBuffer h = ByteBuffer.allocate(24).order(ByteOrder.LITTLE_ENDIAN);
        h.putInt(c).putInt(a0).putInt(a1).putInt(data.length).putInt(sum).putInt(c ^ 0xffffffff);
        out.write(h.array());
        out.write(data);
        out.flush();
    }

    private Packet read() throws Exception {
        byte[] h = readFully(24);
        ByteBuffer bb = ByteBuffer.wrap(h).order(ByteOrder.LITTLE_ENDIAN);
        Packet p = new Packet();
        p.cmd = bb.getInt(); p.arg0 = bb.getInt(); p.arg1 = bb.getInt();
        int len = bb.getInt();
        p.data = readFully(len);
        return p;
    }

    private byte[] readFully(int n) throws Exception {
        byte[] buf = new byte[n];
        int off = 0;
        while (off < n) {
            int r = in.read(buf, off, n - off);
            if (r < 0) throw new EOFException();
            off += r;
        }
        return buf;
    }

    /** Close the ADB connection (used when exiting the app). */
    public synchronized void close() {
        closeQuietly();
    }

    private void closeQuietly() {
        shellLocalId = 0;
        try { if (socket != null) socket.close(); } catch (Throwable ignored) {}
        socket = null;
    }

    private static String encodePubKey(RSAPublicKey key) {
        BigInteger n = key.getModulus();
        int words = 64; // 2048-bit
        BigInteger r32 = BigInteger.ONE.shiftLeft(32);
        BigInteger n0inv = r32.subtract(n.mod(r32).modInverse(r32));
        BigInteger rr = BigInteger.ONE.shiftLeft(4096).mod(n);
        ByteBuffer bb = ByteBuffer.allocate(4 + 4 + 256 + 256 + 4).order(ByteOrder.LITTLE_ENDIAN);
        bb.putInt(words);
        bb.putInt(n0inv.intValue());
        bb.put(toLittleEndian(n, 256));
        bb.put(toLittleEndian(rr, 256));
        bb.putInt(key.getPublicExponent().intValue());
        return Base64.encodeToString(bb.array(), Base64.NO_WRAP);
    }

    private static byte[] toLittleEndian(BigInteger v, int len) {
        byte[] be = v.toByteArray();
        byte[] le = new byte[len];
        for (int i = 0; i < len && i < be.length; i++) le[i] = be[be.length - 1 - i];
        return le;
    }
}
