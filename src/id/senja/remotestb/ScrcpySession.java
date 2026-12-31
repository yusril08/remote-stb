package id.senja.remotestb;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.List;
import java.util.concurrent.LinkedBlockingQueue;

/**
 * One scrcpy-server mirroring session against the STB, replacing the old
 * screenrecord stream.
 *
 * Flow (all over separate ADB connections, since AdbClient does not
 * multiplex): check/push the pinned server binary, launch it with
 * tunnel_forward=true (it listens on localabstract:scrcpy_&lt;scid&gt;),
 * then connect the video stream, then the control stream. The first
 * connection is the only ADB authorization attempt; the rest are only
 * opened after it succeeded, so the TV is not flooded with Allow dialogs.
 *
 * {@link #run()} blocks until the session ends or {@link #stop()} is
 * called. Closing the streams makes the server on the STB exit.
 */
final class ScrcpySession {
    interface Listener {
        void onStatus(String message);
        void onSession(int width, int height);
        void onPacket(boolean config, boolean keyFrame, long ptsUs, byte[] data);
        /** First video packet arrived: ADB is authorized and frames flow. */
        void onFirstFrame();
    }

    private final Identity identity;
    private final String host;
    private final byte[] serverBinary;
    private final Listener listener;

    private volatile boolean stopped;
    private volatile boolean controlReady;
    private volatile boolean gotFirstFrame;
    private volatile String lastServerError;

    private AdbClient launcherClient;
    private AdbClient videoClient;
    private AdbClient controlClient;
    private AdbClient.Stream controlStream;

    // Control writes are serialized on one thread to preserve ordering
    // (DOWN before MOVE before UP) and to honour ADB write credit without
    // blocking the UI thread.
    private final LinkedBlockingQueue<byte[]> controlQueue = new LinkedBlockingQueue<>();
    private Thread controlWriter;

    private final Object endLock = new Object();
    private volatile boolean ended;
    private volatile String endError;

    ScrcpySession(Identity identity, String host, byte[] serverBinary, Listener listener) {
        this.identity = identity;
        this.host = host;
        this.serverBinary = serverBinary;
        this.listener = listener;
    }

    boolean isControlReady() { return controlReady && !stopped; }
    boolean gotFirstFrame() { return gotFirstFrame; }

    /**
     * Run the session (blocking). Returns null on a clean stop, otherwise a
     * short error description for the status line / reconnect backoff.
     */
    String run() {
        try {
            ensureServerPushed();
            if (stopped) return null;
            String socketName = launchServer();
            if (stopped) return null;
            connectVideo(socketName);
            if (stopped) return null;
            connectControl(socketName);
            startControlWriter();
            synchronized (endLock) {
                while (!ended && !stopped) endLock.wait();
            }
            return stopped ? null : endError;
        } catch (Throwable e) {
            if (stopped) return null;
            String msg = e.getMessage();
            if (msg == null || msg.isEmpty()) msg = e.toString();
            if (lastServerError != null && !msg.contains(lastServerError)) {
                msg = msg + " (" + lastServerError + ")";
            }
            return msg;
        } finally {
            closeAll();
        }
    }

    void stop() {
        stopped = true;
        synchronized (endLock) { endLock.notifyAll(); }
        closeAll();
    }

    private void end(String error) {
        synchronized (endLock) {
            if (ended) return;
            ended = true;
            endError = error;
            endLock.notifyAll();
        }
    }

    private synchronized void closeAll() {
        controlReady = false;
        if (controlWriter != null) controlWriter.interrupt();
        // Close video/control first so the server sees its sockets go away
        // and exits; then the launcher connection.
        if (controlClient != null) controlClient.close();
        if (videoClient != null) videoClient.close();
        if (launcherClient != null) launcherClient.close();
    }

    // ------------------------------------------------------------------
    // Setup: push + launch
    // ------------------------------------------------------------------

    private void ensureServerPushed() throws Exception {
        AdbClient check = new AdbClient(identity, host);
        check.setListener(listener::onStatus);
        String out;
        try {
            // First connection of the session = the single authorization
            // attempt. If this throws (not authorized / unreachable), we
            // abort instead of opening more connections.
            out = check.execOutput(
                    "stat -c %s " + ScrcpyProtocol.SERVER_REMOTE_PATH + " 2>/dev/null;"
                            + " sha256sum " + ScrcpyProtocol.SERVER_REMOTE_PATH + " 2>/dev/null",
                    15000);
        } finally {
            check.close();
        }
        if (isServerCurrent(out)) return;

        listener.onStatus("Mengirim scrcpy-server ke STB…");
        AdbClient push = new AdbClient(identity, host);
        try {
            push.pushFile(serverBinary, ScrcpyProtocol.SERVER_REMOTE_PATH);
        } finally {
            push.close();
        }
    }

    private boolean isServerCurrent(String checkOutput) {
        if (checkOutput == null) return false;
        boolean sizeOk = false;
        boolean hashOk = false;
        boolean hashSeen = false;
        for (String line : checkOutput.split("\n")) {
            line = line.trim();
            if (line.equals(String.valueOf(serverBinary.length))) sizeOk = true;
            if (line.length() >= 64 && isHex(line.substring(0, 64))) {
                hashSeen = true;
                if (line.substring(0, 64).equalsIgnoreCase(ScrcpyProtocol.SERVER_SHA256)) {
                    hashOk = true;
                }
            }
        }
        // Hash is authoritative when sha256sum exists on the STB; the file
        // name already contains the pinned version, so size alone is a
        // reasonable fallback.
        return hashSeen ? (sizeOk && hashOk) : sizeOk;
    }

    private static boolean isHex(String s) {
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            boolean ok = (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f')
                    || (c >= 'A' && c <= 'F');
            if (!ok) return false;
        }
        return true;
    }

    private String launchServer() throws Exception {
        int scid = new SecureRandom().nextInt() & 0x7fffffff; // 31-bit
        String scidHex = String.format("%08x", scid);
        String socketName = "scrcpy_" + scidHex;
        // cleanup=false: with cleanup=true the server unlinks its own binary
        // on the STB, defeating the push cache above. We change no settings
        // that cleanup would need to restore (show_touches/stay_awake off,
        // power_off_on_close off). power_on=false: never force the TV on.
        String command = "CLASSPATH=" + ScrcpyProtocol.SERVER_REMOTE_PATH
                + " app_process / com.genymobile.scrcpy.Server " + ScrcpyProtocol.VERSION
                + " scid=" + scidHex
                + " log_level=info"
                + " tunnel_forward=true"
                + " video=true audio=false control=true"
                + " video_codec=h264"
                + " max_size=1280"
                + " video_bit_rate=4000000"
                + " max_fps=60"
                + " show_touches=false"
                + " stay_awake=false"
                + " power_on=false"
                + " power_off_on_close=false"
                + " clipboard_autosync=false"
                + " send_device_meta=false"
                + " cleanup=false";
        launcherClient = new AdbClient(identity, host);
        StringBuilder logTail = new StringBuilder();
        launcherClient.openStream("exec:" + command, new AdbClient.DataListener() {
            @Override public void onData(byte[] data) {
                String text = new String(data, StandardCharsets.UTF_8);
                synchronized (logTail) {
                    logTail.append(text);
                    if (logTail.length() > 8192) {
                        logTail.delete(0, logTail.length() - 8192);
                    }
                    for (String line : text.split("\n")) {
                        line = line.trim();
                        if (line.contains("ERROR")) lastServerError = line;
                    }
                }
            }
            @Override public void onClosed(String error) {
                if (!stopped) {
                    String msg = lastServerError != null
                            ? "scrcpy-server berhenti: " + lastServerError
                            : "scrcpy-server berhenti";
                    end(msg);
                }
            }
        });
        return socketName;
    }

    // ------------------------------------------------------------------
    // Video + control streams
    // ------------------------------------------------------------------

    private void connectVideo(String socketName) throws Exception {
        boolean[] dummySeen = {false};
        ScrcpyProtocol.VideoParser parser = new ScrcpyProtocol.VideoParser(
                true, false, new ScrcpyProtocol.VideoListener() {
            @Override public void onDummyByte() {
                synchronized (dummySeen) {
                    dummySeen[0] = true;
                    dummySeen.notifyAll();
                }
            }
            @Override public void onSession(int width, int height) {
                listener.onSession(width, height);
            }
            @Override public void onPacket(boolean config, boolean keyFrame,
                                           long ptsUs, byte[] data) {
                if (!gotFirstFrame) {
                    gotFirstFrame = true;
                    listener.onFirstFrame();
                }
                listener.onPacket(config, keyFrame, ptsUs, data);
            }
        });
        // connectVideo waits for the dummy byte below: only then has the
        // server accepted the video socket, and only then may the control
        // socket be connected (accept order matters).
        AdbClient.DataListener dataListener = new AdbClient.DataListener() {
            @Override public void onData(byte[] data) {
                try {
                    parser.feed(data);
                } catch (IOException e) {
                    end("stream video rusak: " + e.getMessage());
                    closeAll();
                }
            }
            @Override public void onClosed(String error) {
                synchronized (dummySeen) { dummySeen.notifyAll(); }
                if (!stopped) {
                    end(error != null ? "stream video putus: " + error
                            : "stream video putus");
                }
            }
        };

        // The server needs a moment to start listening; OPEN to a
        // localabstract socket with no listener is rejected (CLSE), so
        // retry for a bounded time. ADB is already authorized by now, so
        // these retries do not trigger Allow dialogs.
        Exception lastFailure = null;
        long deadline = System.currentTimeMillis() + 10000;
        while (!stopped && System.currentTimeMillis() < deadline) {
            videoClient = new AdbClient(identity, host);
            try {
                videoClient.openStream("localabstract:" + socketName, dataListener);
                lastFailure = null;
                break;
            } catch (Exception e) {
                lastFailure = e;
                videoClient.close();
                if (lastServerError != null) break; // server died; don't spin
                Thread.sleep(150);
            }
        }
        if (lastFailure != null) {
            throw new IOException("tidak bisa menyambung stream video scrcpy: "
                    + lastFailure.getMessage());
        }
        if (stopped) return;
        synchronized (dummySeen) {
            long waitDeadline = System.currentTimeMillis() + 5000;
            while (!dummySeen[0] && !stopped && !ended) {
                long wait = waitDeadline - System.currentTimeMillis();
                if (wait <= 0) throw new IOException(
                        "scrcpy-server tidak merespons stream video");
                dummySeen.wait(wait);
            }
            if (!dummySeen[0] && !stopped) {
                throw new IOException(endError != null ? endError
                        : "scrcpy-server tidak merespons stream video");
            }
        }
    }

    private void connectControl(String socketName) throws Exception {
        ScrcpyProtocol.DeviceMessageParser parser =
                new ScrcpyProtocol.DeviceMessageParser(null);
        controlClient = new AdbClient(identity, host);
        controlStream = controlClient.openStream("localabstract:" + socketName,
                new AdbClient.DataListener() {
                    @Override public void onData(byte[] data) {
                        // Device messages (clipboard etc.) must be consumed
                        // so the stream stays in sync; we don't use them.
                        try { parser.feed(data); }
                        catch (IOException ignored) {}
                    }
                    @Override public void onClosed(String error) {
                        controlReady = false;
                        if (!stopped) end("stream kontrol putus");
                    }
                });
        controlReady = true;
    }

    private void startControlWriter() {
        controlWriter = new Thread(() -> {
            while (!stopped) {
                byte[] msg;
                try {
                    msg = controlQueue.take();
                } catch (InterruptedException e) {
                    return;
                }
                // Coalesce queued touch MOVEs: only the latest position
                // matters, stale ones just add latency.
                if (isTouchMove(msg)) {
                    byte[] next;
                    while ((next = controlQueue.peek()) != null && isTouchMove(next)) {
                        msg = controlQueue.poll();
                    }
                }
                try {
                    AdbClient.Stream stream = controlStream;
                    if (stream != null) stream.write(msg);
                } catch (Throwable e) {
                    controlReady = false;
                    if (!stopped) end("gagal mengirim kontrol: " + e.getMessage());
                    return;
                }
            }
        }, "scrcpy-control-writer");
        controlWriter.setDaemon(true);
        controlWriter.start();
    }

    private static boolean isTouchMove(byte[] msg) {
        return msg.length > 1
                && (msg[0] & 0xff) == ScrcpyProtocol.TYPE_INJECT_TOUCH_EVENT
                && (msg[1] & 0xff) == ScrcpyProtocol.ACTION_MOVE;
    }

    // ------------------------------------------------------------------
    // Control API (called from the UI thread; queued in order)
    // ------------------------------------------------------------------

    void injectKeyPress(int keycode) {
        if (isControlReady()) controlQueue.offer(ScrcpyProtocol.encodeKeyPress(keycode));
    }

    void injectText(String text) {
        if (!isControlReady() || text.isEmpty()) return;
        List<byte[]> messages = ScrcpyProtocol.encodeInjectText(text);
        for (byte[] msg : messages) controlQueue.offer(msg);
    }

    void injectTouch(int action, int x, int y, int screenWidth, int screenHeight) {
        if (!isControlReady()) return;
        float pressure = (action == ScrcpyProtocol.ACTION_DOWN
                || action == ScrcpyProtocol.ACTION_MOVE) ? 1f : 0f;
        controlQueue.offer(ScrcpyProtocol.encodeInjectTouch(
                action, 0, x, y, screenWidth, screenHeight, pressure));
    }

    void resetVideo() {
        if (isControlReady()) controlQueue.offer(ScrcpyProtocol.encodeResetVideo());
    }
}
