package id.senja.remotestb;

import java.io.IOException;
import android.util.Log;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.security.cert.Certificate;
import java.security.interfaces.RSAPublicKey;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import javax.net.ssl.SSLSocket;

/**
 * Android TV Remote v2 client.
 * Pairing: TLS port 6467, polo OuterMessage exchange, 6-hex-char code on TV.
 * Remote:  TLS port 6466, RemoteMessage exchange (configure/set-active/ping,
 *          key inject, IME text, voice begin/payload/end).
 * All socket work runs on background threads; callbacks fire on those threads.
 */
final class TvClient {
    interface Listener {
        void onStatus(String status);
        void onPairingCodeNeeded();          // TV is showing the code now
        void onPaired();
        void onConnected(String deviceInfo); // remote session ready
        void onDisconnected(String reason);
        void onVoiceReady(int sessionId);    // TV accepted voice session, start mic
        void onVoiceFailed(String reason);
        void onKeyboardRequested(String value, String label);
    }

    // Feature bits (remote_configure code1)
    private static final int FEATURE_PING = 1;
    private static final int FEATURE_KEY = 2;
    private static final int FEATURE_IME = 4;
    private static final int FEATURE_VOICE = 8;
    private static final int FEATURE_POWER = 32;
    private static final int FEATURE_VOLUME = 64;
    private static final int FEATURE_APP_LINK = 512;
    private static final int WANTED_FEATURES = FEATURE_PING | FEATURE_KEY | FEATURE_IME
            | FEATURE_VOICE | FEATURE_POWER | FEATURE_VOLUME | FEATURE_APP_LINK;

    static final int DIR_START_LONG = 1;
    static final int DIR_END_LONG = 2;
    static final int DIR_SHORT = 3;

    private final Identity identity;
    private final Listener listener;
    private final String host;

    private volatile SSLSocket socket;
    private volatile OutputStream out;
    private volatile boolean closed;
    private volatile boolean remoteReady;
    private int activeFeatures = WANTED_FEATURES;
    private volatile int imeCounter;
    private volatile int imeFieldCounter;
    private volatile boolean hasImeCounter;
    private volatile boolean hasImeFieldCounter;
    private volatile String imeFieldValue = "";
    private volatile String imeFieldLabel = "";

    // pairing state
    private volatile RSAPublicKey serverKey;
    private volatile CountDownLatch pairingDone;
    private volatile String pairingError;

    // voice state
    private volatile boolean voiceWaiting;
    private volatile int voiceSessionId = -1;

    // All socket writes go through this single thread, in order, so UI-thread
    // callers (buttons, pairing dialog) never hit NetworkOnMainThreadException.
    private final ExecutorService writer = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "tv-writer");
        t.setDaemon(true);
        return t;
    });

    TvClient(Identity identity, String host, Listener listener) {
        this.identity = identity;
        this.host = host;
        this.listener = listener;
    }

    boolean isReady() {
        return remoteReady && !closed;
    }

    // ---------------------------------------------------------------- pairing

    /** Start pairing; listener.onPairingCodeNeeded fires when the TV shows a code. */
    void startPairing() {
        new Thread(() -> {
            try {
                listener.onStatus("Menghubungi STB untuk pairing…");
                SSLSocket s = connect(6467);
                socket = s;
                out = s.getOutputStream();
                Certificate[] peer = s.getSession().getPeerCertificates();
                serverKey = (RSAPublicKey) peer[0].getPublicKey();

                Proto.Writer req = new Proto.Writer()
                        .stringField(1, "atvremote")
                        .stringField(2, Identity.CLIENT_NAME);
                send(outer(10, req));
                readPairingLoop(s.getInputStream());
            } catch (Throwable e) {
                if (!closed) listener.onDisconnected("Pairing gagal: " + describe(e));
            }
        }, "pairing").start();
    }

    private void readPairingLoop(InputStream in) throws Exception {
        byte[] raw;
        while (!closed && (raw = Proto.readMessage(in)) != null) {
            List<Proto.Field> msg = Proto.parse(raw);
            long status = Proto.varintOf(msg, 2, 200);
            if (status != 200) {
                pairingError = "STB menolak pairing (status " + status + ")";
                CountDownLatch latch = pairingDone;
                if (latch != null) latch.countDown();
                listener.onDisconnected(pairingError);
                close();
                return;
            }
            if (Proto.first(msg, 11) != null) {           // pairing_request_ack
                Proto.Writer encoding = new Proto.Writer().varintField(1, 3).varintField(2, 6);
                Proto.Writer options = new Proto.Writer()
                        .messageField(1, encoding)
                        .varintField(3, 1);               // preferred_role = INPUT
                send(outer(20, options));
            } else if (Proto.first(msg, 20) != null) {    // options from TV
                Proto.Writer encoding = new Proto.Writer().varintField(1, 3).varintField(2, 6);
                Proto.Writer configuration = new Proto.Writer()
                        .messageField(1, encoding)
                        .varintField(2, 1);               // client_role = INPUT
                send(outer(30, configuration));
            } else if (Proto.first(msg, 31) != null) {    // configuration_ack
                listener.onPairingCodeNeeded();
            } else if (Proto.first(msg, 41) != null) {    // secret_ack
                CountDownLatch latch = pairingDone;
                if (latch != null) latch.countDown();
                closeSocketOnly();
                listener.onPaired();
                return;
            }
        }
        if (!closed) listener.onDisconnected("Koneksi pairing terputus");
    }

    private byte[] outer(int field, Proto.Writer sub) {
        return new Proto.Writer()
                .varintField(1, 2)      // protocol_version
                .varintField(2, 200)    // STATUS_OK
                .messageField(field, sub)
                .toByteArray();
    }

    /** Submit the 6-char code shown on TV. Returns error text or null if sent. */
    String submitPairingCode(String code) {
        try {
            if (serverKey == null || out == null) return "Belum terhubung untuk pairing";
            byte[] secret = PairingSecret.compute(identity.publicKey(), serverKey, code);
            if (secret == null) return "Kode salah, periksa lagi kode di layar STB";
            pairingDone = new CountDownLatch(1);
            pairingError = null;
            send(outer(40, new Proto.Writer().bytesField(1, secret)));
            return null;
        } catch (Exception e) {
            return "Gagal mengirim kode: " + describe(e);
        }
    }

    // ----------------------------------------------------------------- remote

    void connectRemote() {
        new Thread(() -> {
            try {
                Log.d("RemoteSTB","connect start"); listener.onStatus("Menghubungkan ke STB…");
                SSLSocket s = connect(6466);
                s.setKeepAlive(true);
                socket = s;
                out = s.getOutputStream();
                startPingThread();
                readRemoteLoop(s.getInputStream());
            } catch (Throwable e) {
                Log.d("RemoteSTB","connect fail closed="+closed+" "+describe(e)); if (!closed) listener.onDisconnected("Tidak bisa terhubung: " + describe(e));
            }
        }, "remote").start();
    }

    /** Periodic ping so the TV does not drop the idle connection. */
    private void startPingThread() {
        new Thread(() -> {
            int val = 1;
            while (!closed && socket != null && !socket.isClosed()) {
                try {
                    Thread.sleep(15000);
                    if (closed || !remoteReady) continue;
                    send(new Proto.Writer().messageField(8,
                            new Proto.Writer().varintField(1, val++)).toByteArray());
                } catch (Throwable e) {
                    return;
                }
            }
        }, "ping").start();
    }

    private void readRemoteLoop(InputStream in) throws Exception {
        byte[] raw;
        boolean announced = false;
        while (!closed && (raw = Proto.readMessage(in)) != null) {
            List<Proto.Field> msg = Proto.parse(raw);
            Proto.Field f;
            if ((f = Proto.first(msg, 1)) != null) {              // remote_configure
                List<Proto.Field> cfg = f.subFields();
                long supported = Proto.varintOf(cfg, 1, 0);
                activeFeatures = (int) (WANTED_FEATURES & supported);
                if (activeFeatures == 0) activeFeatures = WANTED_FEATURES;
                String info = "";
                Proto.Field di = Proto.first(cfg, 2);
                if (di != null) {
                    List<Proto.Field> d = di.subFields();
                    Proto.Field vendor = Proto.first(d, 2);
                    Proto.Field model = Proto.first(d, 1);
                    info = ((vendor != null ? vendor.string() : "") + " "
                            + (model != null ? model.string() : "")).trim();
                }
                Proto.Writer deviceInfo = new Proto.Writer()
                        .varintField(3, 1)
                        .stringField(4, "1")
                        .stringField(5, "id.senja.remotestb")
                        .stringField(6, "1.0.0");
                send(new Proto.Writer().messageField(1, new Proto.Writer()
                        .varintField(1, activeFeatures)
                        .messageField(2, deviceInfo)).toByteArray());
                if (!announced) {
                    announced = true;
                    remoteReady = true;
                    listener.onConnected(info);
                }
            } else if (Proto.first(msg, 2) != null) {             // remote_set_active
                send(new Proto.Writer().messageField(2,
                        new Proto.Writer().varintField(1, activeFeatures)).toByteArray());
            } else if ((f = Proto.first(msg, 8)) != null) {       // remote_ping_request
                long val = Proto.varintOf(f.subFields(), 1, 0);
                send(new Proto.Writer().messageField(9,
                        new Proto.Writer().varintField(1, val)).toByteArray());
            } else if ((f = Proto.first(msg, 20)) != null) {      // remote_ime_key_inject
                // Live IME counters + focused field state come from here.
                List<Proto.Field> inj = f.subFields();
                Proto.Field appInfo = Proto.first(inj, 1);
                if (appInfo != null) {
                    imeCounter = (int) Proto.varintOf(appInfo.subFields(), 1, imeCounter);
                    hasImeCounter = imeCounter != 0;
                }
                Proto.Field status = Proto.first(inj, 2);
                if (status != null) {
                    int prevFieldCounter = imeFieldCounter;
                    updateTextFieldStatus(status.subFields());
                    // A newly focused text field on the TV (e.g. entering a
                    // search box) switches the phone to the keyboard, like
                    // the Google TV app. Some launchers never send an IME
                    // show-request, so this field-status change is the signal.
                    if (imeFieldCounter > 0 && imeFieldCounter != prevFieldCounter) {
                        listener.onKeyboardRequested(imeFieldValue, imeFieldLabel);
                    }
                }
            } else if ((f = Proto.first(msg, 21)) != null) {      // remote_ime_batch_edit
                List<Proto.Field> b = f.subFields();
                if (!hasImeCounter) imeCounter = (int) Proto.varintOf(b, 1, imeCounter);
                if (!hasImeFieldCounter) imeFieldCounter = (int) Proto.varintOf(b, 2, imeFieldCounter);
            } else if ((f = Proto.first(msg, 22)) != null) {      // remote_ime_show_request
                Proto.Field status = Proto.first(f.subFields(), 2);
                if (status != null) updateTextFieldStatus(status.subFields());
                listener.onKeyboardRequested(imeFieldValue, imeFieldLabel);
            } else if ((f = Proto.first(msg, 30)) != null) {      // remote_voice_begin
                int session = (int) Proto.varintOf(f.subFields(), 1, -1);
                if (voiceWaiting && session >= 0) {
                    voiceWaiting = false;
                    voiceSessionId = session;
                    // Echo begin back, as the protocol expects, then stream audio.
                    send(new Proto.Writer().messageField(30,
                            new Proto.Writer().varintField(1, session)).toByteArray());
                    listener.onVoiceReady(session);
                }
            } else if ((f = Proto.first(msg, 40)) != null) {      // remote_start
                if (!announced) {
                    announced = true;
                    remoteReady = true;
                    listener.onConnected("");
                }
            }
            // volume level (50), ime key inject (20), errors (3): nothing needed
        }
        remoteReady = false;
        Log.d("RemoteSTB","read loop ended closed="+closed);
        if (!closed) listener.onDisconnected("Koneksi ke STB terputus");
    }

    private void updateTextFieldStatus(List<Proto.Field> status) {
        imeFieldCounter = (int) Proto.varintOf(status, 1, imeFieldCounter);
        hasImeFieldCounter = true;
        Proto.Field value = Proto.first(status, 2);
        if (value != null) imeFieldValue = value.string();
        Proto.Field label = Proto.first(status, 6);
        if (label != null && !label.string().isEmpty()) imeFieldLabel = label.string();
    }

    String imeFieldValue() { return imeFieldValue; }
    String imeFieldLabel() { return imeFieldLabel; }

    void sendKey(int keyCode, int direction) {
        if (!isReady()) return;
        try {
            send(new Proto.Writer().messageField(10, new Proto.Writer()
                    .varintField(1, keyCode)
                    .varintField(2, direction)).toByteArray());
        } catch (IOException e) {
            if (!closed) listener.onDisconnected("Koneksi terputus: " + describe(e));
        }
    }

    void sendText(String text) {
        if (!isReady() || text == null || text.isEmpty()) return;
        int param = text.length();
        Proto.Writer imeObject = new Proto.Writer()
                .varintField(1, param).varintField(2, param).stringField(3, text);
        Proto.Writer editInfo = new Proto.Writer()
                .varintField(1, 1).messageField(2, imeObject);
        Proto.Writer batch = new Proto.Writer()
                .varintField(1, imeCounter)
                .varintField(2, imeFieldCounter)
                .messageField(3, editInfo);
        try {
            send(new Proto.Writer().messageField(21, batch).toByteArray());
        } catch (IOException e) {
            if (!closed) listener.onDisconnected("Koneksi terputus: " + describe(e));
        }
    }

    /**
     * Live-sync the phone keyboard to the TV field, like the Google TV app.
     * Insertions go as an IME batch edit carrying the inserted text;
     * deletions/replacements go as a batch edit naming the exact character
     * range to replace (start..end in the old text) with the new text
     * (empty for a pure deletion). Sending DEL key events instead makes
     * many TV apps treat backspace as the Back button, and sending only the
     * shortened full contents is ignored by some launchers.
     */
    void sendLiveEdit(String oldText, String newText) {
        if (!isReady() || oldText.equals(newText)) return;
        int prefix = 0;
        int maxPrefix = Math.min(oldText.length(), newText.length());
        while (prefix < maxPrefix && oldText.charAt(prefix) == newText.charAt(prefix)) prefix++;
        int suffix = 0;
        while (suffix < maxPrefix - prefix
                && oldText.charAt(oldText.length() - 1 - suffix)
                        == newText.charAt(newText.length() - 1 - suffix)) suffix++;
        int deleted = oldText.length() - prefix - suffix;
        String inserted = newText.substring(prefix, newText.length() - suffix);
        if (deleted == 0) {
            sendText(inserted);
            return;
        }
        Proto.Writer imeObject = new Proto.Writer()
                .varintField(1, prefix)
                .varintField(2, prefix + deleted)
                .stringField(3, inserted);
        Proto.Writer editInfo = new Proto.Writer()
                .varintField(1, 1).messageField(2, imeObject);
        Proto.Writer batch = new Proto.Writer()
                .varintField(1, imeCounter)
                .varintField(2, imeFieldCounter)
                .messageField(3, editInfo);
        try {
            send(new Proto.Writer().messageField(21, batch).toByteArray());
        } catch (java.io.IOException e) {
            if (!closed) listener.onDisconnected("Koneksi terputus: " + describe(e));
        }
    }

    // ------------------------------------------------------------------ voice

    /** Press SEARCH and wait for the TV to open a voice session. */
    void startVoice() {
        if (!isReady()) {
            listener.onVoiceFailed("Belum terhubung ke STB");
            return;
        }
        if (voiceWaiting || voiceSessionId >= 0) return;
        voiceWaiting = true;
        sendKey(84, DIR_SHORT); // KEYCODE_SEARCH
        new Thread(() -> {
            try {
                Thread.sleep(3500);
            } catch (InterruptedException ignored) {}
            if (voiceWaiting) {
                voiceWaiting = false;
                listener.onVoiceFailed("STB tidak membuka sesi voice. Coba lagi.");
            }
        }, "voice-timeout").start();
    }

    /** Send one PCM chunk (16-bit mono 8 kHz). Padded to >= 8 KB, split at 20 KB. */
    void sendVoiceChunk(byte[] chunk, int length) {
        int session = voiceSessionId;
        if (session < 0 || closed) return;
        try {
            int offset = 0;
            while (offset < length) {
                int n = Math.min(20 * 1024, length - offset);
                byte[] samples;
                if (n < 8 * 1024) {
                    samples = new byte[8 * 1024];
                    System.arraycopy(chunk, offset, samples, 0, n);
                } else {
                    samples = new byte[n];
                    System.arraycopy(chunk, offset, samples, 0, n);
                }
                send(new Proto.Writer().messageField(31, new Proto.Writer()
                        .varintField(1, session)
                        .bytesField(2, samples)).toByteArray());
                offset += n;
            }
        } catch (IOException e) {
            if (!closed) listener.onDisconnected("Koneksi terputus: " + describe(e));
        }
    }

    void endVoice() {
        int session = voiceSessionId;
        voiceSessionId = -1;
        voiceWaiting = false;
        if (session < 0 || closed) return;
        try {
            send(new Proto.Writer().messageField(32,
                    new Proto.Writer().varintField(1, session)).toByteArray());
        } catch (IOException ignored) {}
    }

    // ------------------------------------------------------------------ misc

    private SSLSocket connect(int port) throws Exception {
        SSLSocket s = (SSLSocket) identity.sslContext().getSocketFactory().createSocket();
        s.connect(new InetSocketAddress(host, port), 4000);
        s.setSoTimeout(4000);
        s.startHandshake();
        s.setSoTimeout(0);
        return s;
    }

    private void send(byte[] msg) throws IOException {
        OutputStream o = out;
        if (o == null) throw new IOException("belum terhubung");
        writer.execute(() -> {
            try {
                Proto.writeMessage(o, msg);
            } catch (Throwable e) {
                if (!closed) listener.onDisconnected("Koneksi terputus: " + describe(e));
            }
        });
    }

    void close() {
        closed = true;
        remoteReady = false;
        closeSocketOnly();
    }

    private void closeSocketOnly() {
        // SSLSocket.close() writes a TLS close_notify, which Android forbids on
        // the main thread (NetworkOnMainThreadException) - always close async.
        final SSLSocket s = socket;
        socket = null;
        out = null;
        if (s == null) return;
        new Thread(() -> {
            try { s.close(); } catch (Throwable ignored) {}
        }, "tv-close").start();
    }

    static String describe(Throwable e) {
        String m = e.getMessage();
        return m != null && !m.isEmpty() ? m : e.getClass().getSimpleName();
    }

    // kept for potential latch-based waits
    boolean awaitPairing(long seconds) throws InterruptedException {
        CountDownLatch latch = pairingDone;
        return latch != null && latch.await(seconds, TimeUnit.SECONDS);
    }
}
