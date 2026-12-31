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
import java.util.ArrayDeque;
import java.util.concurrent.Executors;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

/**
 * Minimal ADB client (TCP 5555): shell input fallback, exec output, file
 * push via the sync protocol, and single streams (e.g. localabstract
 * sockets for scrcpy-server).
 *
 * One AdbClient = one ADB connection carrying at most one open stream at a
 * time; it does not multiplex. Callers that need parallel streams (video,
 * control, launcher) use one AdbClient per stream. ADB flow control is
 * honoured: every incoming WRTE is acked with OKAY, and a WRTE is only
 * sent when the peer has granted credit (the OPEN OKAY, then one OKAY per
 * WRTE we sent).
 */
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
    private final Object writeLock = new Object();
    private Socket socket;
    private InputStream in;
    private OutputStream out;
    private int nextLocalId = 1;
    private int shellLocalId = 0;
    private int shellRemoteId = 0;
    private int peerMaxData = 256 * 1024;
    /** Credit for shell WRTEs: 1 initially, +1 per OKAY from the device. */
    private final Semaphore shellCredit = new Semaphore(0);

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

    /**
     * Run a command and return its stdout (blocking; call off UI thread).
     * Returns "" on any failure. Closes this connection afterwards, so use a
     * dedicated AdbClient (the IME watcher does).
     */
    String shellOutput(String command) {
        try {
            return execOutput(command, 8000);
        } catch (Throwable e) {
            return "";
        } finally {
            closeQuietly();
        }
    }

    /** Like shellOutput but throws on failure (auth, connect, timeout). */
    String execOutput(String command, long timeoutMs) throws Exception {
        StringBuilder sb = new StringBuilder();
        Object lock = new Object();
        boolean[] done = {false};
        Stream stream = openStream("exec:" + command, new DataListener() {
            @Override public void onData(byte[] data) {
                synchronized (lock) {
                    try { sb.append(new String(data, "UTF-8")); }
                    catch (UnsupportedEncodingException ignored) {}
                }
            }
            @Override public void onClosed(String error) {
                synchronized (lock) { done[0] = true; lock.notifyAll(); }
            }
        });
        synchronized (lock) {
            long deadline = System.currentTimeMillis() + timeoutMs;
            while (!done[0]) {
                long wait = deadline - System.currentTimeMillis();
                if (wait <= 0) {
                    stream.close();
                    throw new IOException("perintah ADB timeout: " + command);
                }
                lock.wait(wait);
            }
        }
        stream.close();
        return sb.toString();
    }

    // ------------------------------------------------------------------
    // Single-stream support (sync push, localabstract, long-running exec)
    // ------------------------------------------------------------------

    interface DataListener {
        void onData(byte[] data);
        /** Stream ended; error is null on a clean close by the device. */
        void onClosed(String error);
    }

    /**
     * One open ADB stream on this connection. A reader thread owns all
     * incoming packets: it acks WRTEs, tracks write credit from OKAYs, and
     * delivers payload either to the listener or to an internal queue read
     * with {@link #readFully(int, long)} (when listener is null).
     */
    final class Stream {
        private final int localId;
        private volatile int remoteId;
        private final DataListener dataListener;
        private final Semaphore credit = new Semaphore(0);
        private volatile boolean closed;
        private volatile String closeError;

        // Queue mode (listener == null)
        private final ArrayDeque<byte[]> queue = new ArrayDeque<>();
        private byte[] readChunk;
        private int readPos;

        private Stream(int localId, int remoteId, DataListener dataListener) {
            this.localId = localId;
            this.remoteId = remoteId;
            this.dataListener = dataListener;
        }

        boolean isClosed() { return closed; }

        /** Write payload, split to the peer's max data size, honouring credit. */
        void write(byte[] data) throws Exception {
            int chunkSize = Math.max(1024, Math.min(peerMaxData, 256 * 1024));
            int off = 0;
            while (off < data.length) {
                if (closed) throw new IOException("stream ADB sudah tertutup");
                if (!credit.tryAcquire(15, TimeUnit.SECONDS)) {
                    throw new IOException("timeout menunggu OKAY dari STB");
                }
                if (closed) throw new IOException("stream ADB sudah tertutup");
                int n = Math.min(chunkSize, data.length - off);
                byte[] chunk = new byte[n];
                System.arraycopy(data, off, chunk, 0, n);
                send(WRTE, localId, remoteId, chunk);
                off += n;
            }
        }

        /** Queue mode only: read exactly n bytes or throw on close/timeout. */
        byte[] readFully(int n, long timeoutMs) throws Exception {
            byte[] result = new byte[n];
            int off = 0;
            long deadline = System.currentTimeMillis() + timeoutMs;
            synchronized (queue) {
                while (off < n) {
                    if (readChunk == null || readPos >= readChunk.length) {
                        while (queue.isEmpty()) {
                            if (closed) throw new EOFException(
                                    "stream tertutup" + (closeError != null ? ": " + closeError : ""));
                            long wait = deadline - System.currentTimeMillis();
                            if (wait <= 0) throw new IOException("timeout membaca stream ADB");
                            queue.wait(wait);
                        }
                        readChunk = queue.poll();
                        readPos = 0;
                    }
                    int take = Math.min(n - off, readChunk.length - readPos);
                    System.arraycopy(readChunk, readPos, result, off, take);
                    readPos += take;
                    off += take;
                }
            }
            return result;
        }

        /** Close the stream and the underlying connection. */
        void close() {
            if (!closed) {
                closed = true;
                try { send(CLSE, localId, remoteId, new byte[0]); }
                catch (Throwable ignored) {}
            }
            credit.release(1000); // unblock writers
            synchronized (queue) { queue.notifyAll(); }
            closeQuietly();
        }

        private void readerLoop() {
            String error = null;
            try {
                while (true) {
                    Packet p = read();
                    if (p.cmd == WRTE) {
                        // Ack first so the device can keep sending, then deliver.
                        try { send(OKAY, localId, p.arg0, new byte[0]); }
                        catch (Throwable ignored) {}
                        if (p.data.length > 0) {
                            if (dataListener != null) {
                                dataListener.onData(p.data);
                            } else {
                                synchronized (queue) {
                                    queue.add(p.data);
                                    queue.notifyAll();
                                }
                            }
                        }
                    } else if (p.cmd == OKAY) {
                        credit.release();
                    } else if (p.cmd == CLSE) {
                        try { send(CLSE, localId, p.arg0, new byte[0]); }
                        catch (Throwable ignored) {}
                        break;
                    }
                }
            } catch (Throwable e) {
                if (!closed) error = String.valueOf(e.getMessage());
            } finally {
                closed = true;
                closeError = error;
                credit.release(1000);
                synchronized (queue) { queue.notifyAll(); }
                closeQuietly();
                if (dataListener != null) {
                    try { dataListener.onClosed(error); } catch (Throwable ignored) {}
                }
            }
        }
    }

    /**
     * Open a stream to an ADB destination ("exec:...", "sync:",
     * "localabstract:scrcpy_..."). Blocking. Throws if the device rejects
     * the stream (CLSE), e.g. a localabstract socket nobody listens on yet.
     * Only one stream per AdbClient; the connection is dedicated to it.
     */
    Stream openStream(String destination, DataListener dataListener) throws Exception {
        ensureConnected();
        socket.setSoTimeout(10000);
        int localId = nextLocalId++;
        send(OPEN, localId, 0, (destination + "\0").getBytes("UTF-8"));
        while (true) {
            Packet p = read();
            if (p.cmd == OKAY) {
                Stream stream = new Stream(localId, p.arg0, dataListener);
                stream.credit.release(); // the OPEN OKAY grants the first WRTE
                socket.setSoTimeout(0);
                Thread reader = new Thread(stream::readerLoop, "adb-stream");
                reader.setDaemon(true);
                reader.start();
                return stream;
            } else if (p.cmd == CLSE) {
                closeQuietly();
                throw new IOException("stream ditolak STB: " + destination);
            }
            // Any other packet here is unexpected; keep waiting for OKAY/CLSE.
        }
    }

    /**
     * Push a file via the ADB sync protocol (SEND/DATA/DONE). Blocking.
     * The connection is closed afterwards.
     */
    void pushFile(byte[] data, String remotePath) throws Exception {
        Stream stream = openStream("sync:", null);
        try {
            // SEND: "path,mode" with mode as decimal (420 = 0644)
            byte[] sendArg = (remotePath + ",420").getBytes("UTF-8");
            stream.write(syncRequest("SEND", sendArg));
            int off = 0;
            while (off < data.length) {
                int n = Math.min(64 * 1024, data.length - off);
                byte[] chunk = new byte[n];
                System.arraycopy(data, off, chunk, 0, n);
                stream.write(syncRequest("DATA", chunk));
                off += n;
            }
            // DONE: mtime (seconds) as the length field
            ByteBuffer done = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN);
            done.put("DONE".getBytes("UTF-8"));
            done.putInt((int) (System.currentTimeMillis() / 1000));
            stream.write(done.array());
            byte[] response = stream.readFully(8, 15000);
            String id = new String(response, 0, 4, "UTF-8");
            int len = ByteBuffer.wrap(response, 4, 4).order(ByteOrder.LITTLE_ENDIAN).getInt();
            if ("FAIL".equals(id)) {
                String msg = len > 0 && len < 4096
                        ? new String(stream.readFully(len, 5000), "UTF-8") : "";
                throw new IOException("push ke STB gagal: " + msg);
            }
            if (!"OKAY".equals(id)) {
                throw new IOException("respons sync tidak dikenal: " + id);
            }
            try { stream.write(syncRequest("QUIT", new byte[0])); }
            catch (Throwable ignored) {}
        } finally {
            stream.close();
        }
    }

    private static byte[] syncRequest(String id, byte[] payload) throws Exception {
        ByteBuffer buf = ByteBuffer.allocate(8 + payload.length)
                .order(ByteOrder.LITTLE_ENDIAN);
        buf.put(id.getBytes("UTF-8"));
        buf.putInt(payload.length);
        buf.put(payload);
        return buf.array();
    }

    // ------------------------------------------------------------------
    // Connection / auth / persistent shell
    // ------------------------------------------------------------------

    private void ensureConnected() throws Exception {
        if (socket != null && socket.isConnected() && !socket.isClosed()) return;
        socket = new Socket();
        socket.connect(new InetSocketAddress(host, 5555), 4000);
        socket.setTcpNoDelay(true);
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
        if (p.arg1 > 0) peerMaxData = p.arg1;
    }

    private void ensureShell() throws Exception {
        if (shellLocalId != 0) return;
        shellLocalId = nextLocalId++;
        send(OPEN, shellLocalId, 0, "shell:\0".getBytes("UTF-8"));
        Packet p = read();
        if (p.cmd != OKAY) { shellLocalId = 0; throw new IOException("shell gagal dibuka"); }
        shellRemoteId = p.arg0;
        shellCredit.drainPermits();
        shellCredit.release(); // the OPEN OKAY grants the first WRTE
        Thread reader = new Thread(() -> {
            try {
                while (true) {
                    Packet q = read();
                    if (q.cmd == WRTE) send(OKAY, shellLocalId, q.arg0, new byte[0]);
                    else if (q.cmd == OKAY) shellCredit.release();
                    else if (q.cmd == CLSE) break;
                }
            } catch (Throwable ignored) {}
            shellLocalId = 0;
            shellCredit.release(1000);
            closeQuietly();
        }, "adb-shell-reader");
        reader.setDaemon(true);
        reader.start();
    }

    private void writeShell(String text) throws Exception {
        // Honour ADB flow control, but never block input forever if an OKAY
        // was lost; the command is small and the shell reader keeps acking.
        shellCredit.tryAcquire(3, TimeUnit.SECONDS);
        send(WRTE, shellLocalId, shellRemoteId, text.getBytes("UTF-8"));
    }

    private static class Packet { int cmd, arg0, arg1; byte[] data; }

    private void send(int c, int a0, int a1, byte[] data) throws Exception {
        int sum = 0;
        for (byte b : data) sum += b & 0xff;
        ByteBuffer h = ByteBuffer.allocate(24).order(ByteOrder.LITTLE_ENDIAN);
        h.putInt(c).putInt(a0).putInt(a1).putInt(data.length).putInt(sum).putInt(c ^ 0xffffffff);
        synchronized (writeLock) {
            out.write(h.array());
            out.write(data);
            out.flush();
        }
    }

    private Packet read() throws Exception {
        byte[] h = readFully(24);
        ByteBuffer bb = ByteBuffer.wrap(h).order(ByteOrder.LITTLE_ENDIAN);
        Packet p = new Packet();
        p.cmd = bb.getInt(); p.arg0 = bb.getInt(); p.arg1 = bb.getInt();
        int len = bb.getInt();
        if (len < 0 || len > 16 * 1024 * 1024) {
            throw new IOException("packet ADB tidak valid, panjang " + len);
        }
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
