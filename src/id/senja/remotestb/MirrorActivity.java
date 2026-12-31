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
 * Screen mirror + touch control ("scrcpy-lite"): H.264 from the STB's
 * screenrecord over ADB, decoded with MediaCodec; taps/swipes go back
 * through ADB input. screenrecord stops after 3 minutes, so the stream
 * is restarted automatically while this screen is open.
 */
public class MirrorActivity extends Activity implements SurfaceHolder.Callback {
    private static final int VIDEO_W = 1280, VIDEO_H = 720;
    private static final int STB_W = 1920, STB_H = 1080;

    private String host;
    private AdbClient streamClient;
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

    // Annex-B reassembly: bytes accumulate here, complete NAL units are queued.
    private final ArrayDeque<byte[]> nalQueue = new ArrayDeque<>();
    private byte[] pending = new byte[0];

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
        enter.setOnClickListener(v -> input("input keyevent 66"));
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
                if (deletions > 0) {
                    StringBuilder cmd = new StringBuilder("input keyevent");
                    for (int i = 0; i < deletions; i++) cmd.append(" 67");
                    input(cmd.toString());
                }
                String added = now.substring(prefix);
                if (!added.isEmpty()) input("input text " + shellQuote(added));
                lastTyped = now;
            }
        });
        keyboardInput.setOnEditorActionListener((v, actionId, event) -> {
            input("input keyevent 66");
            return true;
        });

        LinearLayout controls = new LinearLayout(this);
        controls.setOrientation(LinearLayout.HORIZONTAL);
        controls.setGravity(Gravity.CENTER);
        controls.setPadding(dp(12), dp(14), dp(12), dp(12));
        controls.addView(controlButton("←  Back", () -> input("input keyevent 4")));
        controls.addView(controlButton("⌂  Home", () -> input("input keyevent 3")));
        controls.addView(controlButton("⏯  Play/Pause", () -> input("input keyevent 85")));
        root.addView(controls);

        LinearLayout dpad = new LinearLayout(this);
        dpad.setOrientation(LinearLayout.VERTICAL);
        dpad.setGravity(Gravity.CENTER);
        dpad.setPadding(0, dp(6), 0, dp(10));
        dpad.addView(dpadRow(spacer(),
                roundButton("↑", false, () -> input("input keyevent 19")), spacer()));
        dpad.addView(dpadRow(
                roundButton("←", false, () -> input("input keyevent 21")),
                roundButton("OK", true, () -> input("input keyevent 23")),
                roundButton("→", false, () -> input("input keyevent 22"))));
        dpad.addView(dpadRow(spacer(),
                roundButton("↓", false, () -> input("input keyevent 20")), spacer()));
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

    private boolean onSurfaceTouch(View v, MotionEvent e) {
        float scaleX = (float) STB_W / v.getWidth();
        float scaleY = (float) STB_H / v.getHeight();
        int x = (int) (e.getX() * scaleX);
        int y = (int) (e.getY() * scaleY);
        switch (e.getAction()) {
            case MotionEvent.ACTION_DOWN:
                downX = x; downY = y; downAt = System.currentTimeMillis();
                return true;
            case MotionEvent.ACTION_UP:
                long dur = Math.max(50, System.currentTimeMillis() - downAt);
                float dist = Math.abs(x - downX) + Math.abs(y - downY);
                if (dist < 24 && dur < 400) {
                    input("input tap " + x + " " + y);
                } else {
                    input("input swipe " + (int) downX + " " + (int) downY
                            + " " + x + " " + y + " " + Math.min(dur, 1500));
                }
                return true;
        }
        return false;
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

    private void input(String command) {
        if (inputClient != null) inputClient.sendCommand(command);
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
                // No warmUp()/watchTextField() yet: parallel ADB connections
                // each trigger an Allow dialog on the TV. The stream below is
                // the single authorization attempt; the IME watcher starts
                // once frames arrive (i.e. ADB is authorized).
                startCodec();
                streamLoop(identity);
            } catch (Throwable e) {
                runOnUiThread(() -> statusView.setText(
                        "Gagal membuka layar: " + e.getMessage()
                        + " (pastikan ADB STB menyala dan sudah diizinkan)"));
            }
        }, "mirror").start();
    }

    private void streamLoop(Identity identity) {
        while (running && surfaceReady) {
            streamClient = new AdbClient(identity, host);
            streamClient.setListener(msg -> runOnUiThread(() -> statusView.setText(msg)));
            final boolean[] gotData = {false};
            streamClient.startScreenStream(new AdbClient.StreamListener() {
                @Override public void onData(byte[] data) {
                    if (!gotData[0]) {
                        gotData[0] = true;
                        watchTextField(identity);
                        runOnUiThread(() -> statusView.setText(
                                "Terhubung — ketuk/geser layar untuk mengontrol STB."));
                    }
                    feed(data);
                }
                @Override public void onClosed(String error) {}
            });
            // startScreenStream blocks until the stream ends (max ~3 min).
            if (running && surfaceReady) {
                runOnUiThread(() -> statusView.setText(gotData[0]
                        ? "Menyambung ulang layar…"
                        : "Belum terhubung — pastikan ADB STB menyala dan izin debugging di TV disetujui. Mencoba lagi…"));
                // Back off harder when we never got frames (likely waiting on
                // ADB authorization) to avoid flooding the TV with dialogs.
                try { Thread.sleep(gotData[0] ? 600 : 5000); } catch (InterruptedException ignored) {}
                restartCodec();
            }
        }
    }

    private void stopMirror() {
        running = false;
        if (streamClient != null) streamClient.stopStream();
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

    private void startCodec() throws Exception {
        codec = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_VIDEO_AVC);
        MediaFormat format = MediaFormat.createVideoFormat(
                MediaFormat.MIMETYPE_VIDEO_AVC, VIDEO_W, VIDEO_H);
        // Low-latency decode: don't let the codec buffer frames.
        if (android.os.Build.VERSION.SDK_INT >= 30)
            format.setInteger(MediaFormat.KEY_LOW_LATENCY, 1);
        format.setInteger(MediaFormat.KEY_PRIORITY, 0);
        format.setFloat(MediaFormat.KEY_OPERATING_RATE, 60f);
        codec.configure(format, surfaceView.getHolder().getSurface(), null, 0);
        codec.start();
        feeder = new Thread(this::drainLoop, "mirror-drain");
        feeder.setDaemon(true);
        feeder.start();
    }

    private void restartCodec() {
        stopCodec();
        synchronized (nalQueue) { nalQueue.clear(); pending = new byte[0]; }
        if (running && surfaceReady) {
            try { startCodec(); } catch (Throwable ignored) {}
        }
    }

    private void stopCodec() {
        MediaCodec c = codec;
        codec = null;
        if (c != null) {
            try { c.stop(); } catch (Throwable ignored) {}
            try { c.release(); } catch (Throwable ignored) {}
        }
    }

    /** Split the Annex-B stream into NAL units and queue them for the codec. */
    private void feed(byte[] data) {
        synchronized (nalQueue) {
            byte[] merged = new byte[pending.length + data.length];
            System.arraycopy(pending, 0, merged, 0, pending.length);
            System.arraycopy(data, 0, merged, pending.length, data.length);
            int start = findStartCode(merged, 0);
            if (start < 0) { pending = merged; return; }
            int pos = start;
            while (true) {
                int next = findStartCode(merged, pos + 3);
                if (next < 0) break;
                byte[] nal = new byte[next - pos];
                System.arraycopy(merged, pos, nal, 0, nal.length);
                nalQueue.add(nal);
                pos = next;
            }
            pending = new byte[merged.length - pos];
            System.arraycopy(merged, pos, pending, 0, pending.length);
            nalQueue.notifyAll();
        }
    }

    private static int nalType(byte[] nal) {
        int i = 0;
        while (i < nal.length && nal[i] == 0) i++;
        if (i >= nal.length || nal[i] != 1 || i + 1 >= nal.length) return -1;
        return nal[i + 1] & 0x1f;
    }

    private static int findStartCode(byte[] b, int from) {
        for (int i = Math.max(0, from); i + 2 < b.length; i++) {
            if (b[i] == 0 && b[i + 1] == 0 && b[i + 2] == 1) {
                return (i > 0 && b[i - 1] == 0) ? i - 1 : i;
            }
        }
        return -1;
    }

    private void drainLoop() {
        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        while (running) {
            MediaCodec c = codec;
            if (c == null) {
                try { Thread.sleep(100); } catch (InterruptedException ignored) {}
                continue;
            }
            try {
                int inIndex = c.dequeueInputBuffer(10000);
                if (inIndex >= 0) {
                    java.util.List<byte[]> batch = new java.util.ArrayList<>();
                    synchronized (nalQueue) {
                        while (nalQueue.isEmpty() && running && codec == c) nalQueue.wait(200);
                        // If we fell behind, skip to the newest keyframe
                        // instead of playing stale frames (the main lag source).
                        if (nalQueue.size() > 90) {
                            java.util.List<byte[]> all = new java.util.ArrayList<>(nalQueue);
                            nalQueue.clear();
                            int idr = -1;
                            for (int i = all.size() - 1; i >= 0; i--) {
                                if (nalType(all.get(i)) == 5) { idr = i; break; }
                            }
                            if (idr >= 0) {
                                for (int i = Math.max(0, idr - 2); i < all.size(); i++)
                                    nalQueue.add(all.get(i));
                            } else {
                                nalQueue.addAll(all.subList(
                                        Math.max(0, all.size() - 30), all.size()));
                            }
                        }
                        while (!nalQueue.isEmpty() && batch.size() < 24)
                            batch.add(nalQueue.poll());
                    }
                    ByteBuffer input = c.getInputBuffer(inIndex);
                    if (!batch.isEmpty() && input != null) {
                        input.clear();
                        int written = 0;
                        for (byte[] nal : batch) {
                            int n = Math.min(nal.length, input.capacity() - written);
                            if (n <= 0) break;
                            input.put(nal, 0, n);
                            written += n;
                        }
                        c.queueInputBuffer(inIndex, 0, written,
                                System.nanoTime() / 1000, 0);
                    } else {
                        c.queueInputBuffer(inIndex, 0, 0, 0, 0);
                    }
                }
                int outIndex;
                while ((outIndex = c.dequeueOutputBuffer(info, 0)) >= 0) {
                    c.releaseOutputBuffer(outIndex, true);
                }
            } catch (Throwable e) {
                if (!running) return;
                try { Thread.sleep(200); } catch (InterruptedException ignored) {}
            }
        }
    }
}
