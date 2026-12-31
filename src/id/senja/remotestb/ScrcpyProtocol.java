package id.senja.remotestb;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * Wire protocol of the pinned scrcpy-server (see {@link #VERSION}).
 *
 * The scrcpy protocol is internal and changes between releases, so this
 * implementation follows the server sources of exactly that tag
 * (doc/develop.md, device/DesktopConnection.java, device/Streamer.java,
 * control/ControlMessageReader.java, control/DeviceMessageWriter.java in
 * Genymobile/scrcpy v5.2) and must be updated together with the bundled
 * server binary. All multi-byte integers are big-endian.
 *
 * Pure Java (no Android imports) so it can be unit-tested on the JVM.
 */
final class ScrcpyProtocol {
    private ScrcpyProtocol() {}

    /** Pinned scrcpy-server version; client and server must match exactly. */
    static final String VERSION = "5.2";
    /** Asset name of the official server binary inside the APK. */
    static final String SERVER_ASSET = "scrcpy-server-v" + VERSION;
    /** Where the server is pushed on the STB. */
    static final String SERVER_REMOTE_PATH =
            "/data/local/tmp/scrcpy-server-v" + VERSION + ".jar";
    /** SHA-256 of the official scrcpy-server-v5.2 release asset. */
    static final String SERVER_SHA256 =
            "24c077cb675b72adfa759e9d46a561585201a999fba172e196de85c71aae7e56";

    // Codec ids (Streamer.writeVideoHeader): ASCII "h264" as u32.
    static final int CODEC_ID_H264 = 0x68323634;

    // Frame header flags: top bits of the u64 PTS field (Streamer.java).
    private static final long FLAG_SESSION = 1L << 63;
    private static final long FLAG_CONFIG = 1L << 62;
    private static final long FLAG_KEY_FRAME = 1L << 61;
    private static final long PTS_MASK = FLAG_KEY_FRAME - 1;

    private static final int DEVICE_NAME_FIELD_LENGTH = 64;
    private static final int MAX_PACKET_SIZE = 8 * 1024 * 1024;

    // Control message types (ControlMessage.java).
    static final int TYPE_INJECT_KEYCODE = 0;
    static final int TYPE_INJECT_TEXT = 1;
    static final int TYPE_INJECT_TOUCH_EVENT = 2;
    static final int TYPE_RESET_VIDEO = 17;

    // KeyEvent / MotionEvent actions.
    static final int ACTION_DOWN = 0;
    static final int ACTION_UP = 1;
    static final int ACTION_MOVE = 2;
    static final int ACTION_CANCEL = 3;

    /** ControlMessageReader.INJECT_TEXT_MAX_LENGTH (bytes of UTF-8). */
    static final int INJECT_TEXT_MAX_BYTES = 300;

    // ------------------------------------------------------------------
    // Control message encoding (client -> device)
    // ------------------------------------------------------------------

    /** inject_keycode: type u8, action u8, keycode i32, repeat i32, metaState i32. */
    static byte[] encodeInjectKeycode(int action, int keycode) {
        ByteArrayOutputStream out = new ByteArrayOutputStream(14);
        out.write(TYPE_INJECT_KEYCODE);
        out.write(action);
        writeInt(out, keycode);
        writeInt(out, 0); // repeat
        writeInt(out, 0); // metaState
        return out.toByteArray();
    }

    /** A full key press (DOWN+UP) in a single write. */
    static byte[] encodeKeyPress(int keycode) {
        byte[] down = encodeInjectKeycode(ACTION_DOWN, keycode);
        byte[] up = encodeInjectKeycode(ACTION_UP, keycode);
        byte[] both = new byte[down.length + up.length];
        System.arraycopy(down, 0, both, 0, down.length);
        System.arraycopy(up, 0, both, down.length, up.length);
        return both;
    }

    /**
     * inject_text: type u8, length u32, UTF-8 bytes. Long text is split into
     * chunks of at most {@link #INJECT_TEXT_MAX_BYTES} bytes without splitting
     * a code point.
     */
    static List<byte[]> encodeInjectText(String text) {
        List<byte[]> messages = new ArrayList<>();
        StringBuilder chunk = new StringBuilder();
        int chunkBytes = 0;
        for (int i = 0; i < text.length();) {
            int cp = text.codePointAt(i);
            int cpBytes = utf8Length(cp);
            if (chunkBytes + cpBytes > INJECT_TEXT_MAX_BYTES && chunk.length() > 0) {
                messages.add(encodeInjectTextChunk(chunk.toString()));
                chunk.setLength(0);
                chunkBytes = 0;
            }
            chunk.appendCodePoint(cp);
            chunkBytes += cpBytes;
            i += Character.charCount(cp);
        }
        if (chunk.length() > 0) messages.add(encodeInjectTextChunk(chunk.toString()));
        return messages;
    }

    private static byte[] encodeInjectTextChunk(String text) {
        byte[] utf8 = text.getBytes(StandardCharsets.UTF_8);
        ByteArrayOutputStream out = new ByteArrayOutputStream(5 + utf8.length);
        out.write(TYPE_INJECT_TEXT);
        writeInt(out, utf8.length);
        out.write(utf8, 0, utf8.length);
        return out.toByteArray();
    }

    private static int utf8Length(int codePoint) {
        if (codePoint < 0x80) return 1;
        if (codePoint < 0x800) return 2;
        if (codePoint < 0x10000) return 3;
        return 4;
    }

    /**
     * inject_touch_event: type u8, action u8, pointerId i64,
     * position (x i32, y i32, screenWidth u16, screenHeight u16),
     * pressure u16 fixed-point (0xffff = 1.0), actionButton i32, buttons i32.
     * Coordinates are in video-stream pixels.
     */
    static byte[] encodeInjectTouch(int action, long pointerId, int x, int y,
                                    int screenWidth, int screenHeight, float pressure) {
        ByteArrayOutputStream out = new ByteArrayOutputStream(32);
        out.write(TYPE_INJECT_TOUCH_EVENT);
        out.write(action);
        writeLong(out, pointerId);
        writeInt(out, x);
        writeInt(out, y);
        writeShort(out, screenWidth);
        writeShort(out, screenHeight);
        int p = Math.round(Math.max(0f, Math.min(1f, pressure)) * 0xffff);
        writeShort(out, p);
        writeInt(out, 0); // actionButton
        writeInt(out, 0); // buttons
        return out.toByteArray();
    }

    /** reset_video: type u8 only. Asks the server for a fresh config+keyframe. */
    static byte[] encodeResetVideo() {
        return new byte[]{(byte) TYPE_RESET_VIDEO};
    }

    private static void writeInt(ByteArrayOutputStream out, int v) {
        out.write((v >>> 24) & 0xff);
        out.write((v >>> 16) & 0xff);
        out.write((v >>> 8) & 0xff);
        out.write(v & 0xff);
    }

    private static void writeLong(ByteArrayOutputStream out, long v) {
        for (int i = 7; i >= 0; i--) out.write((int) (v >>> (i * 8)) & 0xff);
    }

    private static void writeShort(ByteArrayOutputStream out, int v) {
        out.write((v >>> 8) & 0xff);
        out.write(v & 0xff);
    }

    // ------------------------------------------------------------------
    // Video stream parsing (device -> client)
    // ------------------------------------------------------------------

    interface VideoListener {
        /** Dummy byte received: the forward connection really reached the server. */
        void onDummyByte();
        /** Capture session (re)started with this video size. */
        void onSession(int width, int height);
        /** One access unit (Annex-B). Config packets carry SPS/PPS. */
        void onPacket(boolean config, boolean keyFrame, long ptsUs, byte[] data);
    }

    /**
     * Incremental parser for the video socket:
     * [dummy byte] [device meta: 64-byte name] codec id u32, then a sequence
     * of session packets (12 bytes, MSB set) and media packets
     * (12-byte header: ptsAndFlags u64 + size u32, then payload).
     */
    static final class VideoParser {
        private final VideoListener listener;
        private final boolean expectDummyByte;
        private final boolean expectDeviceMeta;

        private byte[] buffer = new byte[64 * 1024];
        private int start = 0;
        private int end = 0;

        private enum State { DUMMY, DEVICE_META, CODEC_ID, HEADER, PAYLOAD }
        private State state;
        private long pendingPtsAndFlags;
        private int pendingSize = -1;

        VideoParser(boolean expectDummyByte, boolean expectDeviceMeta,
                    VideoListener listener) {
            this.expectDummyByte = expectDummyByte;
            this.expectDeviceMeta = expectDeviceMeta;
            this.listener = listener;
            this.state = expectDummyByte ? State.DUMMY
                    : expectDeviceMeta ? State.DEVICE_META : State.CODEC_ID;
        }

        void feed(byte[] data) throws IOException {
            append(data);
            drain();
        }

        private void append(byte[] data) {
            int len = end - start;
            if (end + data.length > buffer.length) {
                int needed = len + data.length;
                byte[] next = new byte[Math.max(needed, buffer.length * 2)];
                System.arraycopy(buffer, start, next, 0, len);
                buffer = next;
                start = 0;
                end = len;
            } else if (start > 0 && len + data.length > buffer.length - start) {
                System.arraycopy(buffer, start, buffer, 0, len);
                start = 0;
                end = len;
            }
            System.arraycopy(data, 0, buffer, end, data.length);
            end += data.length;
        }

        private int available() { return end - start; }

        private int readInt() {
            int v = ((buffer[start] & 0xff) << 24)
                    | ((buffer[start + 1] & 0xff) << 16)
                    | ((buffer[start + 2] & 0xff) << 8)
                    | (buffer[start + 3] & 0xff);
            start += 4;
            return v;
        }

        private long readLong() {
            long hi = readInt() & 0xffffffffL;
            long lo = readInt() & 0xffffffffL;
            return (hi << 32) | lo;
        }

        private void drain() throws IOException {
            while (true) {
                switch (state) {
                    case DUMMY:
                        if (available() < 1) return;
                        start += 1; // value is always 0
                        listener.onDummyByte();
                        state = expectDeviceMeta ? State.DEVICE_META : State.CODEC_ID;
                        break;
                    case DEVICE_META:
                        if (available() < DEVICE_NAME_FIELD_LENGTH) return;
                        start += DEVICE_NAME_FIELD_LENGTH; // device name, unused
                        state = State.CODEC_ID;
                        break;
                    case CODEC_ID: {
                        if (available() < 4) return;
                        int codecId = readInt();
                        if (codecId == 0 || codecId == 1) {
                            // Streamer.writeDisableStream: 0 = disabled, 1 = error
                            throw new IOException(codecId == 1
                                    ? "scrcpy-server gagal memulai stream video"
                                    : "stream video dinonaktifkan server");
                        }
                        if (codecId != CODEC_ID_H264) {
                            throw new IOException("codec video tidak dikenal: 0x"
                                    + Integer.toHexString(codecId));
                        }
                        state = State.HEADER;
                        break;
                    }
                    case HEADER: {
                        if (available() < 12) return;
                        long ptsAndFlags = readLong();
                        int sizeOrWidth = readInt();
                        if ((ptsAndFlags & FLAG_SESSION) != 0) {
                            // Session packet: flags u32 (already consumed as the
                            // high half), then width i32, height i32. We have
                            // read 12 bytes: flags+width in ptsAndFlags halves,
                            // height in sizeOrWidth. Reconstruct:
                            int width = (int) (ptsAndFlags & 0xffffffffL);
                            int height = sizeOrWidth;
                            if (width <= 0 || height <= 0 || width > 16384 || height > 16384) {
                                throw new IOException("ukuran sesi video tidak valid: "
                                        + width + "x" + height);
                            }
                            listener.onSession(width, height);
                            // stay in HEADER state
                        } else {
                            if (sizeOrWidth < 0 || sizeOrWidth > MAX_PACKET_SIZE) {
                                throw new IOException("ukuran packet video tidak valid: "
                                        + sizeOrWidth);
                            }
                            pendingPtsAndFlags = ptsAndFlags;
                            pendingSize = sizeOrWidth;
                            state = State.PAYLOAD;
                        }
                        break;
                    }
                    case PAYLOAD: {
                        if (available() < pendingSize) return;
                        byte[] payload = new byte[pendingSize];
                        System.arraycopy(buffer, start, payload, 0, pendingSize);
                        start += pendingSize;
                        boolean config = (pendingPtsAndFlags & FLAG_CONFIG) != 0;
                        boolean keyFrame = (pendingPtsAndFlags & FLAG_KEY_FRAME) != 0;
                        long pts = config ? 0 : (pendingPtsAndFlags & PTS_MASK);
                        pendingSize = -1;
                        state = State.HEADER;
                        listener.onPacket(config, keyFrame, pts, payload);
                        break;
                    }
                }
                if (start == end) { start = 0; end = 0; }
            }
        }
    }

    // ------------------------------------------------------------------
    // Device message parsing (device -> client, on the control socket)
    // ------------------------------------------------------------------

    interface DeviceMessageListener {
        void onClipboard(String text);
    }

    /**
     * Incremental parser for device messages (DeviceMessageWriter):
     * type 0 = clipboard (length u32 + UTF-8), 1 = ack clipboard
     * (sequence i64), 2 = UHID output (id u16, length u16, data).
     * We only surface clipboard text; the rest is consumed and dropped so
     * the stream stays in sync.
     */
    static final class DeviceMessageParser {
        private final DeviceMessageListener listener;
        private byte[] buffer = new byte[4096];
        private int start = 0;
        private int end = 0;

        DeviceMessageParser(DeviceMessageListener listener) {
            this.listener = listener;
        }

        void feed(byte[] data) throws IOException {
            int len = end - start;
            if (end + data.length > buffer.length) {
                byte[] next = new byte[Math.max(len + data.length, buffer.length * 2)];
                System.arraycopy(buffer, start, next, 0, len);
                buffer = next;
                start = 0;
                end = len;
            }
            System.arraycopy(data, 0, buffer, end, data.length);
            end += data.length;
            drain();
        }

        private int available() { return end - start; }

        private int peekInt(int offset) {
            int i = start + offset;
            return ((buffer[i] & 0xff) << 24) | ((buffer[i + 1] & 0xff) << 16)
                    | ((buffer[i + 2] & 0xff) << 8) | (buffer[i + 3] & 0xff);
        }

        private void drain() throws IOException {
            while (available() >= 1) {
                int type = buffer[start] & 0xff;
                switch (type) {
                    case 0: { // clipboard
                        if (available() < 5) return;
                        int len = peekInt(1);
                        if (len < 0 || len > (1 << 18)) {
                            throw new IOException("pesan clipboard tidak valid");
                        }
                        if (available() < 5 + len) return;
                        String text = new String(buffer, start + 5, len,
                                StandardCharsets.UTF_8);
                        start += 5 + len;
                        if (listener != null) listener.onClipboard(text);
                        break;
                    }
                    case 1: // ack clipboard: sequence i64
                        if (available() < 9) return;
                        start += 9;
                        break;
                    case 2: { // UHID output: id u16, length u16, data
                        if (available() < 5) return;
                        int len = ((buffer[start + 3] & 0xff) << 8)
                                | (buffer[start + 4] & 0xff);
                        if (available() < 5 + len) return;
                        start += 5 + len;
                        break;
                    }
                    default:
                        throw new IOException("tipe pesan device tidak dikenal: " + type);
                }
                if (start == end) { start = 0; end = 0; }
            }
        }
    }
}
