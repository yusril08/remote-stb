package id.senja.remotestb;

import android.app.Activity;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.media.MediaCodec;
import android.media.MediaFormat;
import android.os.Bundle;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.nio.ByteBuffer;
import java.util.ArrayDeque;

/**
 * Screen mirror + touch control backed by the real scrcpy-server
 * (pinned version, pushed to the STB over ADB; see ScrcpySession).
 * H.264 is decoded with MediaCodec; touch/key/text go back over the
 * scrcpy control socket in real time. The old ADB {@code input ...}
 * shell commands remain only as a fallback while the control socket
 * is not ready yet.
 */
public class MirrorActivity extends Activity implements SurfaceHolder.Callback {
    private static final int DEFAULT_VIDEO_W = 1280, DEFAULT_VIDEO_H = 720;

    private String host;
    private volatile ScrcpySession session;
    private byte[] serverBinary;
    /** Actual video stream size from the scrcpy session packet. */
    private volatile int streamW = DEFAULT_VIDEO_W, streamH = DEFAULT_VIDEO_H;
    private AdbClient inputClient;
    private SurfaceView surfaceView;
    private TextView statusView;
    private LinearLayout keyboardBar;
    private EditText keyboardInput;
    private String lastTyped = "";
    private boolean keyboardAutoShown;
    private MediaCodec codec;
    private volatile boolean running;
    private volatile boolean surfaceReady;
    private Thread feeder;

    // Access units from scrcpy, queued for the decoder feeder thread.
    private static final class Frame {
        final byte[] data;
        final boolean config;
        final boolean keyFrame;
        final long ptsUs;
        Frame(byte[] data, boolean config, boolean keyFrame, long ptsUs) {
            this.data = data;
            this.config = config;
            this.keyFrame = keyFrame;
            this.ptsUs = ptsUs;
        }
    }
    private final ArrayDeque<Frame> frameQueue = new ArrayDeque<>();
    private int codecW = DEFAULT_VIDEO_W, codecH = DEFAULT_VIDEO_H;

    private int dp(int v) { return (int) (v * getResources().getDisplayMetrics().density); }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        host = getIntent().getStringExtra("host");

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Color.rgb(0x14, 0x14, 0x16));

        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setPadding(dp(16), dp(12), dp(16), dp(8));
        TextView title = new TextView(this);
        title.setText("🖥  Layar STB");
        title.setTextColor(Color.WHITE);
        title.setTextSize(18);
        title.setTypeface(null, android.graphics.Typeface.BOLD);
        header.addView(title, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        Button close = pillButton("Tutup");
        close.setOnClickListener(v -> finish());
        header.addView(close);
        root.addView(header);

        statusView = new TextView(this);
        statusView.setText("Menyambung ke layar STB… kalau muncul dialog izin debugging di TV, pilih Izinkan (centang selalu izinkan).");
        statusView.setTextColor(Color.rgb(0xAA, 0xAA, 0xB0));
        statusView.setTextSize(13);
        statusView.setPadding(dp(16), 0, dp(16), dp(8));
        root.addView(statusView);

        surfaceView = new SurfaceView(this);
        surfaceView.getHolder().addCallback(this);
        int width = getResources().getDisplayMetrics().widthPixels;
        root.addView(surfaceView, new LinearLayout.LayoutParams(width, width * 9 / 16));
        surfaceView.setOnTouchListener(this::onSurfaceTouch);

        keyboardBar = new LinearLayout(this);
        keyboardBar.setOrientation(LinearLayout.HORIZONTAL);
        keyboardBar.setGravity(Gravity.CENTER_VERTICAL);
        keyboardBar.setPadding(dp(12), dp(10), dp(12), dp(2));
        keyboardBar.setVisibility(View.GONE);
        keyboardInput = new EditText(this);
        keyboardInput.setHint("Ketik di sini, langsung terkirim ke STB…");
        keyboardInput.setHintTextColor(Color.rgb(0x88, 0x88, 0x90));
        keyboardInput.setTextColor(Color.WHITE);
        keyboardInput.setSingleLine(true);
        keyboardInput.setImeOptions(android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH);
        GradientDrawable inputBg = new GradientDrawable();
        inputBg.setColor(Color.rgb(0x24, 0x24, 0x2A));
        inputBg.setCornerRadius(dp(24));
        inputBg.setStroke(dp(1), Color.rgb(0x4A, 0x4A, 0x55));
        keyboardInput.setBackground(inputBg);
        keyboardInput.setPadding(dp(16), dp(12), dp(16), dp(12));
        keyboardBar.addView(keyboardInput, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        Button enter = pillButton("⏎ Enter");
        LinearLayout.LayoutParams enterLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, dp(48));
        enterLp.setMargins(dp(8), 0, 0, 0);
        enter.setLayoutParams(enterLp);
        enter.setPadding(dp(18), 0, dp(18), 0);
        enter.setOnClickListener(v -> sendKey(66));
        keyboardBar.addView(enter);
        root.addView(keyboardBar);
        keyboardInput.addTextChangedListener(new android.text.TextWatcher() {
            @Override public void beforeTextChanged(CharSequence c, int a, int b, int d) {}
            @Override public void onTextChanged(CharSequence c, int a, int b, int d) {}
            @Override public void afterTextChanged(android.text.Editable e) {
                String now = e.toString();
                if (now.equals(lastTyped)) return;
                int prefix = 0;
                while (prefix < Math.min(now.length(), lastTyped.length())
                        && now.charAt(prefix) == lastTyped.charAt(prefix)) prefix++;
                int deletions = lastTyped.length() - prefix;
                for (int i = 0; i < deletions; i++) sendKey(67);
                String added = now.substring(prefix);
                if (!added.isEmpty()) sendText(added);
                lastTyped = now;
            }
        });
        keyboardInput.setOnEditorActionListener((v, actionId, event) -> {
            sendKey(66);
            return true;
        });

        LinearLayout controls = new LinearLayout(this);
        controls.setOrientation(LinearLayout.HORIZONTAL);
        controls.setGravity(Gravity.CENTER);
        controls.setPadding(dp(12), dp(14), dp(12), dp(12));
        controls.addView(controlButton("←  Back", () -> sendKey(4)));
        controls.addView(controlButton("⌂  Home", () -> sendKey(3)));
        controls.addView(controlButton("⏯  Play/Pause", () -> sendKey(85)));
        root.addView(controls);

        LinearLayout dpad = new LinearLayout(this);
        dpad.setOrientation(LinearLayout.VERTICAL);
        dpad.setGravity(Gravity.CENTER);
        dpad.setPadding(0, dp(6), 0, dp(10));
        dpad.addView(dpadRow(spacer(),
                roundButton("↑", false, () -> sendKey(19)), spacer()));
        dpad.addView(dpadRow(
                roundButton("←", false, () -> sendKey(21)),
                roundButton("OK", true, () -> sendKey(23)),
                roundButton("→", false, () -> sendKey(22))));
        dpad.addView(dpadRow(spacer(),
                roundButton("↓", false, () -> sendKey(20)), spacer()));
        root.addView(dpad);

        TextView hint = new TextView(this);
        hint.setText("Ketuk layar untuk tap, geser untuk swipe di STB.");
        hint.setTextColor(Color.rgb(0x88, 0x88, 0x90));
        hint.setTextSize(13);
        hint.setGravity(Gravity.CENTER);
        root.addView(hint);

        setContentView(root);
    }

    private Button pillButton(String text) {
        Button b = new Button(this);
        b.setText(text);
        b.setAllCaps(false);
        b.setTextColor(Color.WHITE);
        b.setTextSize(15);
        b.setTypeface(null, android.graphics.Typeface.BOLD);
        b.setStateListAnimator(null);
        GradientDrawable bg = new GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                new int[]{Color.rgb(0x3A, 0x3A, 0x42), Color.rgb(0x24, 0x24, 0x2A)});
        bg.setCornerRadius(dp(24));
        bg.setStroke(dp(1), Color.rgb(0x4A, 0x4A, 0x55));
        b.setBackground(bg);
        b.setElevation(dp(3));
        return b;
    }

    private Button roundButton(String text, boolean primary, Runnable action) {
        Button b = new Button(this);
        b.setText(text);
        b.setAllCaps(false);
        b.setTextColor(Color.WHITE);
        b.setTextSize(primary ? 16 : 20);
        b.setTypeface(null, android.graphics.Typeface.BOLD);
        b.setStateListAnimator(null);
        b.setPadding(0, 0, 0, 0);
        GradientDrawable bg;
        if (primary) {
            bg = new GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT,
                    new int[]{Color.rgb(0x5B, 0x5B, 0xD6), Color.rgb(0x8B, 0x5C, 0xF6)});
        } else {
            bg = new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                    new int[]{Color.rgb(0x3A, 0x3A, 0x42), Color.rgb(0x24, 0x24, 0x2A)});
            bg.setStroke(dp(1), Color.rgb(0x4A, 0x4A, 0x55));
        }
        bg.setShape(GradientDrawable.OVAL);
        b.setBackground(bg);
        b.setElevation(dp(4));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(dp(68), dp(68));
        lp.setMargins(dp(5), dp(5), dp(5), dp(5));
        b.setLayoutParams(lp);
        b.setOnClickListener(v -> action.run());
        return b;
    }

    private View spacer() {
        View v = new View(this);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(dp(68), dp(68));
        lp.setMargins(dp(5), dp(5), dp(5), dp(5));
        v.setLayoutParams(lp);
        return v;
    }

    private LinearLayout dpadRow(View... views) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER);
        for (View v : views) row.addView(v);
        return row;
    }

    private Button controlButton(String text, Runnable action) {
        Button b = pillButton(text);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, dp(52), 1);
        lp.setMargins(dp(4), 0, dp(4), 0);
        b.setLayoutParams(lp);
        b.setOnClickListener(v -> action.run());
        return b;
    }

    private float downX, downY;
    private long downAt;
    private int activePointerId = -1;

    private boolean onSurfaceTouch(View v, MotionEvent e) {
        // Scale to video-stream pixels; the server maps them to the display.
        int x = clamp((int) (e.getX() * streamW / Math.max(1, v.getWidth())), 0, streamW - 1);
        int y = clamp((int) (e.getY() * streamH / Math.max(1, v.getHeight())), 0, streamH - 1);
        ScrcpySession s = session;
        switch (e.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                downX = x; downY = y; downAt = System.currentTimeMillis();
                activePointerId = e.getPointerId(0);
                if (s != null && s.isControlReady()) {
                    s.injectTouch(ScrcpyProtocol.ACTION_DOWN, x, y, streamW, streamH);
                }
                return true;
            case MotionEvent.ACTION_MOVE:
                if (s != null && s.isControlReady()
                        && e.findPointerIndex(activePointerId) >= 0) {
                    s.injectTouch(ScrcpyProtocol.ACTION_MOVE, x, y, streamW, streamH);
                }
                return true;
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL: {
                int action = e.getActionMasked() == MotionEvent.ACTION_UP
                        ? ScrcpyProtocol.ACTION_UP : ScrcpyProtocol.ACTION_CANCEL;
                if (s != null && s.isControlReady()) {
                    s.injectTouch(action, x, y, streamW, streamH);
                } else if (action == ScrcpyProtocol.ACTION_UP) {
                    // Control socket not ready: old shell fallback. Its
                    // coordinates are display pixels (1920x1080 on the STB),
                    // so scale from stream pixels by the same aspect ratio.
                    float scale = 1920f / streamW;
                    long dur = Math.max(50, System.currentTimeMillis() - downAt);
                    float dist = Math.abs(x - downX) + Math.abs(y - downY);
                    if (dist < 16 && dur < 400) {
                        input("input tap " + (int) (x * scale) + " " + (int) (y * scale));
                    } else {
                        input("input swipe " + (int) (downX * scale) + " " + (int) (downY * scale)
                                + " " + (int) (x * scale) + " " + (int) (y * scale)
                                + " " + Math.min(dur, 1500));
                    }
                }
                activePointerId = -1;
                return true;
            }
        }
        return false;
    }

    private static int clamp(int v, int min, int max) {
        return Math.max(min, Math.min(max, v));
    }

    private static String shellQuote(String text) {
        // input text treats %s as space; quote the rest for the shell.
        String t = text.replace("%", "%%").replace(" ", "%s")
                .replace("'", "'\\''");
        return "'" + t + "'";
    }

    private void showKeyboardBar(boolean show) {
        runOnUiThread(() -> {
            if (show && keyboardBar.getVisibility() != View.VISIBLE) {
                keyboardAutoShown = true;
                lastTyped = "";
                keyboardInput.setText("");
                keyboardBar.setVisibility(View.VISIBLE);
                keyboardInput.requestFocus();
                android.view.inputmethod.InputMethodManager imm =
                        (android.view.inputmethod.InputMethodManager)
                                getSystemService(INPUT_METHOD_SERVICE);
                imm.showSoftInput(keyboardInput,
                        android.view.inputmethod.InputMethodManager.SHOW_IMPLICIT);
                statusView.setText("Kolom teks di STB aktif — ketik dari HP.");
            } else if (!show && keyboardAutoShown
                    && keyboardBar.getVisibility() == View.VISIBLE) {
                keyboardAutoShown = false;
                keyboardBar.setVisibility(View.GONE);
                android.view.inputmethod.InputMethodManager imm =
                        (android.view.inputmethod.InputMethodManager)
                                getSystemService(INPUT_METHOD_SERVICE);
                imm.hideSoftInputFromWindow(keyboardInput.getWindowToken(), 0);
            }
        });
    }

    /** Poll the STB: when a text field opens there, pop our keyboard up. */
    private boolean imeWatchStarted;

    private void watchTextField(Identity identity) {
        if (imeWatchStarted) return;
        imeWatchStarted = true;
        new Thread(() -> {
            boolean last = false;
            AdbClient watcher = new AdbClient(identity, host);
            while (running) {
                String out = watcher.shellOutput(
                        "dumpsys input_method | grep mInputShown");
                boolean shown = out.contains("mInputShown=true");
                if (shown != last) {
                    last = shown;
                    showKeyboardBar(shown);
                }
                // Empty output usually means ADB is not authorized yet;
                // poll slowly then so we don't flood the TV with Allow dialogs.
                try { Thread.sleep(out.isEmpty() ? 10000 : 1500); }
                catch (InterruptedException ignored) {}
            }
            imeWatchStarted = false;
        }, "ime-watch").start();
    }

    /** Shell fallback, only while the scrcpy control socket is not ready. */
    private void input(String command) {
        if (inputClient != null) inputClient.sendCommand(command);
    }

    private void sendKey(int keycode) {
        ScrcpySession s = session;
        if (s != null && s.isControlReady()) s.injectKeyPress(keycode);
        else input("input keyevent " + keycode);
    }

    private void sendText(String text) {
        ScrcpySession s = session;
        if (s != null && s.isControlReady()) s.injectText(text);
        else input("input text " + shellQuote(text));
    }

    @Override
    public void surfaceCreated(SurfaceHolder holder) {
        surfaceReady = true;
        startMirror();
    }

    @Override
    public void surfaceChanged(SurfaceHolder holder, int format, int width, int height) {}

    @Override
    public void surfaceDestroyed(SurfaceHolder holder) {
        surfaceReady = false;
        stopMirror();
    }

    private void startMirror() {
        if (running || host == null) {
            if (host == null) statusView.setText("STB belum dipilih.");
            return;
        }
        running = true;
        new Thread(() -> {
            try {
                Identity identity = Identity.loadOrCreate(this);
                inputClient = new AdbClient(identity, host);
                if (serverBinary == null) serverBinary = readServerAsset();
                // No warmUp()/watchTextField() yet: parallel ADB connections
                // each trigger an Allow dialog on the TV. The scrcpy session
                // below starts with a single authorization attempt; the IME
                // watcher starts once frames arrive (ADB authorized).
                startCodec(streamW, streamH);
                streamLoop(identity);
            } catch (Throwable e) {
                runOnUiThread(() -> statusView.setText(
                        "Gagal membuka layar: " + e.getMessage()
                        + " (pastikan ADB STB menyala dan sudah diizinkan)"));
            }
        }, "mirror").start();
    }

    private byte[] readServerAsset() throws Exception {
        try (java.io.InputStream in = getAssets().open(ScrcpyProtocol.SERVER_ASSET);
             java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream()) {
            byte[] buf = new byte[64 * 1024];
            int n;
            while ((n = in.read(buf)) >= 0) out.write(buf, 0, n);
            return out.toByteArray();
        }
    }

    private void streamLoop(Identity identity) {
        while (running && surfaceReady) {
            ScrcpySession current = new ScrcpySession(identity, host, serverBinary,
                    new ScrcpySession.Listener() {
                        @Override public void onStatus(String message) {
                            runOnUiThread(() -> statusView.setText(message));
                        }
                        @Override public void onSession(int width, int height) {
                            streamW = width;
                            streamH = height;
                            if (width != codecW || height != codecH) {
                                restartCodec(width, height);
                            }
                        }
                        @Override public void onPacket(boolean config, boolean keyFrame,
                                                       long ptsUs, byte[] data) {
                            feedFrame(config, keyFrame, ptsUs, data);
                        }
                        @Override public void onFirstFrame() {
                            watchTextField(identity);
                            runOnUiThread(() -> statusView.setText(
                                    "Terhubung — ketuk/geser layar untuk mengontrol STB."));
                        }
                    });
            session = current;
            // Blocks until the session ends; no more 3-minute restart.
            String error = current.run();
            boolean gotFrames = current.gotFirstFrame();
            if (session == current) session = null;
            if (running && surfaceReady) {
                String message = gotFrames
                        ? "Menyambung ulang layar…"
                        : "Belum terhubung — pastikan ADB STB menyala dan izin debugging di TV disetujui. Mencoba lagi…";
                if (error != null && !gotFrames) message = error + " — mencoba lagi…";
                final String status = message;
                runOnUiThread(() -> statusView.setText(status));
                // Back off harder when we never got frames (likely waiting on
                // ADB authorization) to avoid flooding the TV with dialogs.
                try { Thread.sleep(gotFrames ? 600 : 5000); } catch (InterruptedException ignored) {}
                restartCodec(streamW, streamH);
            }
        }
    }

    private void stopMirror() {
        running = false;
        ScrcpySession current = session;
        session = null;
        if (current != null) current.stop();
        stopCodec();
    }

    @Override
    protected void onPause() {
        // Leaving the mirror (back to remote mode): keyboard must go too.
        keyboardAutoShown = false;
        if (keyboardBar != null) keyboardBar.setVisibility(View.GONE);
        android.view.inputmethod.InputMethodManager imm =
                (android.view.inputmethod.InputMethodManager)
                        getSystemService(INPUT_METHOD_SERVICE);
        if (imm != null && keyboardInput != null)
            imm.hideSoftInputFromWindow(keyboardInput.getWindowToken(), 0);
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        stopMirror();
        super.onDestroy();
    }

    // ---------- H.264 decoding ----------

    private synchronized void startCodec(int width, int height) throws Exception {
        codecW = width;
        codecH = height;
        codec = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_VIDEO_AVC);
        MediaFormat format = MediaFormat.createVideoFormat(
                MediaFormat.MIMETYPE_VIDEO_AVC, width, height);
        // Low-latency decode: don't let the codec buffer frames.
        if (android.os.Build.VERSION.SDK_INT >= 30)
            format.setInteger(MediaFormat.KEY_LOW_LATENCY, 1);
        format.setInteger(MediaFormat.KEY_PRIORITY, 0);
        format.setFloat(MediaFormat.KEY_OPERATING_RATE, 60f);
        // Keyframes at 4 Mbps can be large; ask for roomy input buffers.
        format.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 2 * 1024 * 1024);
        codec.configure(format, surfaceView.getHolder().getSurface(), null, 0);
        codec.start();
        if (feeder == null || !feeder.isAlive()) {
            feeder = new Thread(this::drainLoop, "mirror-drain");
            feeder.setDaemon(true);
            feeder.start();
        }
        synchronized (frameQueue) { frameQueue.notifyAll(); }
    }

    private synchronized void restartCodec(int width, int height) {
        stopCodec();
        synchronized (frameQueue) { frameQueue.clear(); }
        if (running && surfaceReady) {
            try { startCodec(width, height); } catch (Throwable ignored) {}
        }
    }

    private synchronized void stopCodec() {
        MediaCodec c = codec;
        codec = null;
        if (c != null) {
            try { c.stop(); } catch (Throwable ignored) {}
            try { c.release(); } catch (Throwable ignored) {}
        }
        synchronized (frameQueue) { frameQueue.notifyAll(); }
    }

    /** Queue one access unit from scrcpy for the decoder. */
    private void feedFrame(boolean config, boolean keyFrame, long ptsUs, byte[] data) {
        synchronized (frameQueue) {
            frameQueue.add(new Frame(data, config, keyFrame, ptsUs));
            frameQueue.notifyAll();
        }
    }

    /**
     * If the decoder fell behind, skip stale frames up to the newest
     * keyframe (keeping its config packet) instead of playing old video.
     * Returns true if frames were dropped without a usable keyframe, in
     * which case the caller asks the server for a fresh keyframe.
     */
    private boolean dropStaleFramesLocked() {
        if (frameQueue.size() <= 60) return false;
        java.util.List<Frame> all = new java.util.ArrayList<>(frameQueue);
        int key = -1;
        for (int i = all.size() - 1; i >= 0; i--) {
            if (all.get(i).keyFrame) { key = i; break; }
        }
        frameQueue.clear();
        if (key > 0) {
            // Keep the config packet right before the keyframe, if present.
            int from = all.get(key - 1).config ? key - 1 : key;
            frameQueue.addAll(all.subList(from, all.size()));
            return false;
        }
        if (key == 0) {
            frameQueue.addAll(all);
            return false;
        }
        // No keyframe queued: P-frames without their references are useless.
        // Keep only config packets and request a video reset.
        for (Frame f : all) if (f.config) frameQueue.add(f);
        return true;
    }

    private void drainLoop() {
        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        long lastResetAt = 0;
        while (true) {
            MediaCodec c = codec;
            if (!running && c == null) return;
            if (c == null) {
                synchronized (frameQueue) {
                    try { frameQueue.wait(200); } catch (InterruptedException ignored) {}
                }
                continue;
            }
            try {
                Frame frame = null;
                synchronized (frameQueue) {
                    boolean needReset = dropStaleFramesLocked();
                    if (needReset && System.currentTimeMillis() - lastResetAt > 2000) {
                        lastResetAt = System.currentTimeMillis();
                        ScrcpySession s = session;
                        if (s != null) s.resetVideo();
                    }
                    while (frameQueue.isEmpty() && running && codec == c) {
                        frameQueue.wait(200);
                    }
                    if (codec == c && !frameQueue.isEmpty()) frame = frameQueue.poll();
                }
                if (frame != null) {
                    int inIndex = c.dequeueInputBuffer(10000);
                    if (inIndex >= 0) {
                        ByteBuffer input = c.getInputBuffer(inIndex);
                        if (input != null && frame.data.length <= input.capacity()) {
                            input.clear();
                            input.put(frame.data);
                            int flags = frame.config
                                    ? MediaCodec.BUFFER_FLAG_CODEC_CONFIG : 0;
                            long pts = frame.config ? 0
                                    : frame.ptsUs > 0 ? frame.ptsUs
                                    : System.nanoTime() / 1000;
                            c.queueInputBuffer(inIndex, 0, frame.data.length, pts, flags);
                        } else {
                            // Oversized access unit: drop it and ask for a
                            // fresh keyframe rather than feeding a truncated
                            // frame to the decoder.
                            c.queueInputBuffer(inIndex, 0, 0, 0, 0);
                            if (System.currentTimeMillis() - lastResetAt > 2000) {
                                lastResetAt = System.currentTimeMillis();
                                ScrcpySession s = session;
                                if (s != null) s.resetVideo();
                            }
                        }
                    } else {
                        // No input buffer free: put the frame back at the head
                        // unless it is already stale.
                        synchronized (frameQueue) {
                            if (frameQueue.size() <= 60) frameQueue.addFirst(frame);
                        }
                    }
                }
                int outIndex;
                while ((outIndex = c.dequeueOutputBuffer(info, 0)) >= 0) {
                    c.releaseOutputBuffer(outIndex, true);
                }
            } catch (Throwable e) {
                if (!running && codec == null) return;
                try { Thread.sleep(200); } catch (InterruptedException ignored) {}
            }
        }
    }
}
