package id.senja.remotestb;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.MediaRecorder;
import android.net.nsd.NsdManager;
import android.net.nsd.NsdServiceInfo;
import android.net.wifi.WifiManager;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.Editable;
import android.text.InputType;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.view.MotionEvent;
import android.view.KeyEvent;
import android.view.View;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.view.Window;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.net.InetAddress;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Standalone Android TV remote (like the Google TV app remote screen).
 * Discovery via mDNS (_androidtvremote2._tcp) + manual IP, pairing code,
 * D-pad/keys, keyboard text, hold-to-talk voice streamed to the TV.
 */
public class MainActivity extends Activity implements TvClient.Listener {
    // RemoteKeyCode values
    private static final int KEY_HOME = 3, KEY_BACK = 4;
    private static final int KEY_UP = 19, KEY_DOWN = 20, KEY_LEFT = 21, KEY_RIGHT = 22;
    private static final int KEY_CENTER = 23, KEY_VOL_UP = 24, KEY_VOL_DOWN = 25;
    private static final int KEY_POWER = 26, KEY_ENTER = 66, KEY_DEL = 67;
    private static final int KEY_MENU = 82, KEY_MUTE = 164, KEY_PLAY_PAUSE = 85, KEY_REWIND = 89, KEY_FAST_FORWARD = 90;

    private static final int REQ_RECORD = 7;

    private final Handler ui = new Handler(Looper.getMainLooper());
    private SharedPreferences prefs;
    private Identity identity;
    private TvClient client;
    private AdbClient adbClient;
    private volatile boolean remoteConnected;
    private String deviceIp;
    private String deviceName = "Pilih STB";
    private boolean pairingInProgress;
    private boolean foreground;
    private int reconnectAttempts;
    private final Runnable reconnectTask = () -> {
        // Never reconnect over a pending pairing: connectRemote() closes the
        // pairing client, so the code on the TV disappears before entry.
        if (!pairingInProgress && deviceIp != null && (client == null || !client.isReady())) {
            setStatus("Menghubungkan ulang ke STB…");
            connectRemote(deviceIp, deviceName);
        }
    };

    private long lastConnectAt;
    private volatile boolean connecting;
    private int clientGen;
    private final Runnable watchdogTask = new Runnable() {
        @Override public void run() {
            if (!pairingInProgress && identity != null && deviceIp != null
                    && (client == null || !client.isReady())
                    && System.currentTimeMillis() - lastConnectAt > 4000) {
                reconnectTask.run();
            }
            ui.postDelayed(this, 3000);
        }
    };

    private TextView deviceLabel;
    private TextView statusLabel;
    private TextView reconnectButton;
    private IconButton micButton;
    private View mainView;
    private View keyboardView;
    private EditText keyboardInput;
    private TextView keyboardDeviceLabel;
    private boolean keyboardOpen;
    private boolean mirrorWasOpen;
    private long ignoreKeyboardUntil;
    private boolean suppressWatcher;
    private String lastSyncedText = "";

    // voice
    private volatile boolean micHeld;
    private volatile boolean recording;
    private AudioRecord audioRecord;
    private Thread recordThread;

    // discovery
    private NsdManager nsd;
    private NsdManager.DiscoveryListener discoveryListener;
    private WifiManager.MulticastLock multicastLock;
    private final Map<String, String> foundDevices = new LinkedHashMap<>(); // name -> ip
    private AlertDialog pickerDialog;
    private LinearLayout pickerList;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        requestWindowFeature(Window.FEATURE_NO_TITLE);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        prefs = getSharedPreferences("remote", MODE_PRIVATE);
        final Thread.UncaughtExceptionHandler prev = Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler((t, e) -> {
            try {
                java.io.StringWriter sw = new java.io.StringWriter();
                e.printStackTrace(new java.io.PrintWriter(sw));
                prefs.edit().putString("lastCrash", sw.toString()).commit();
            } catch (Throwable ignored) {}
            if (prev != null) prev.uncaughtException(t, e);
        });
        deviceIp = prefs.getString("ip", null);
        deviceName = prefs.getString("name", "Pilih STB");
        buildUi();
        String crash = prefs.getString("lastCrash", null);
        if (crash != null) {
            prefs.edit().remove("lastCrash").apply();
            TextView tv = new TextView(this);
            tv.setText(crash);
            tv.setTextSize(11);
            tv.setPadding(dp(16), dp(8), dp(16), dp(8));
            ScrollView sv = new ScrollView(this);
            sv.addView(tv);
            new AlertDialog.Builder(this)
                    .setTitle("Error terakhir (screenshot ini ke Senja)")
                    .setView(sv)
                    .setPositiveButton("Tutup", null)
                    .show();
        }
        new Thread(() -> {
            try {
                identity = Identity.loadOrCreate(this);
                ui.post(this::autoConnect);
            } catch (Exception e) {
                ui.post(() -> setStatus("Gagal membuat identitas: " + TvClient.describe(e)));
            }
        }, "identity").start();
    }

    /** Fully exit: stop keep-alive service/notification and all connections. */
    private void exitApp() {
        ui.removeCallbacks(watchdogTask);
        ui.removeCallbacks(reconnectTask);
        pairingInProgress = false;
        remoteConnected = false;
        stopDiscovery();
        stopRecording(true);
        if (client != null) client.close();
        if (adbClient != null) adbClient.close();
        try { stopService(new Intent(this, KeepAliveService.class)); } catch (Throwable ignored) {}
        finishAndRemoveTask();
    }

    @Override
    protected void onDestroy() {
        stopDiscovery();
        stopRecording(true);
        if (client != null) client.close();
        super.onDestroy();
    }

    // ------------------------------------------------------------------- UI

    private int dp(float v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }

    private void buildUi() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Color.rgb(0x2b, 0x2b, 0x2e));
        root.setPadding(dp(18), dp(14), dp(18), dp(18));

        // Top row: close | device pill | power
        LinearLayout top = new LinearLayout(this);
        top.setOrientation(LinearLayout.HORIZONTAL);
        top.setGravity(Gravity.CENTER_VERTICAL);

        IconButton close = new IconButton(this, IconButton.CLOSE, false);
        close.setOnClickListener(v -> showDevicePicker());
        top.addView(close, new LinearLayout.LayoutParams(dp(52), dp(52)));

        LinearLayout pill = new LinearLayout(this);
        pill.setOrientation(LinearLayout.HORIZONTAL);
        pill.setGravity(Gravity.CENTER);
        GradientDrawable pillBg = new GradientDrawable();
        pillBg.setColor(Color.rgb(0x8f, 0xe3, 0xa8));
        pillBg.setCornerRadius(dp(26));
        pill.setBackground(pillBg);
        pill.setPadding(dp(16), 0, dp(16), 0);
        TextView tvIcon = new TextView(this);
        tvIcon.setText("▣  ");
        tvIcon.setTextColor(Color.rgb(0x1c, 0x3a, 0x26));
        tvIcon.setTextSize(16);
        pill.addView(tvIcon);
        deviceLabel = new TextView(this);
        deviceLabel.setText(deviceName);
        deviceLabel.setTextColor(Color.rgb(0x1c, 0x3a, 0x26));
        deviceLabel.setTextSize(16);
        pill.addView(deviceLabel);
        TextView chevron = new TextView(this);
        chevron.setText("  ⌄");
        chevron.setTextColor(Color.rgb(0x1c, 0x3a, 0x26));
        chevron.setTextSize(16);
        pill.addView(chevron);
        pill.setOnClickListener(v -> showDevicePicker());
        LinearLayout.LayoutParams pillLp = new LinearLayout.LayoutParams(0, dp(52), 1f);
        pillLp.leftMargin = dp(14);
        pillLp.rightMargin = dp(14);
        top.addView(pill, pillLp);

        IconButton power = new IconButton(this, IconButton.POWER, false);
        bindKey(power, KEY_POWER);
        top.addView(power, new LinearLayout.LayoutParams(dp(52), dp(52)));
        root.addView(top);

        statusLabel = new TextView(this);
        statusLabel.setTextColor(Color.rgb(0xbb, 0xbb, 0xbe));
        statusLabel.setTextSize(13);
        statusLabel.setGravity(Gravity.CENTER);
        statusLabel.setPadding(0, dp(8), 0, dp(2));
        statusLabel.setText("Menyiapkan…");
        root.addView(statusLabel);

        reconnectButton = new TextView(this);
        reconnectButton.setText("Hubungkan Ulang");
        reconnectButton.setTextColor(Color.WHITE);
        reconnectButton.setTextSize(15);
        reconnectButton.setGravity(Gravity.CENTER);
        GradientDrawable rbBg = new GradientDrawable();
        rbBg.setColor(Color.rgb(0x2e, 0x7d, 0x4f));
        rbBg.setCornerRadius(dp(24));
        reconnectButton.setBackground(rbBg);
        reconnectButton.setPadding(dp(28), dp(12), dp(28), dp(12));
        reconnectButton.setVisibility(View.GONE);
        reconnectButton.setOnClickListener(v -> {
            if (deviceIp == null) return;
            connecting = false;
            lastConnectAt = 0;
            reconnectAttempts = 0;
            setStatus("Menghubungkan ulang…");
            connectRemote(deviceIp, deviceName);
        });
        LinearLayout rbRow = new LinearLayout(this);
        rbRow.setGravity(Gravity.CENTER);
        rbRow.setPadding(0, dp(6), 0, dp(2));
        rbRow.addView(reconnectButton);
        root.addView(rbRow);

        // Open keyboard pill
        LinearLayout kbRow = new LinearLayout(this);
        kbRow.setGravity(Gravity.CENTER);
        LinearLayout kb = new LinearLayout(this);
        kb.setOrientation(LinearLayout.HORIZONTAL);
        kb.setGravity(Gravity.CENTER);
        GradientDrawable kbBg = new GradientDrawable();
        kbBg.setColor(Color.TRANSPARENT);
        kbBg.setCornerRadius(dp(24));
        kbBg.setStroke(dp(1), Color.rgb(0x66, 0x66, 0x6a));
        kb.setBackground(kbBg);
        kb.setPadding(dp(18), dp(6), dp(18), dp(6));
        IconButton kbIcon = new IconButton(this, IconButton.KEYBOARD, true);
        kbIcon.setBackgroundColor(Color.TRANSPARENT);
        kb.addView(kbIcon, new LinearLayout.LayoutParams(dp(34), dp(30)));
        TextView kbText = new TextView(this);
        kbText.setText("  Open keyboard");
        kbText.setTextColor(Color.WHITE);
        kbText.setTextSize(15);
        kb.addView(kbText);
        kb.setOnClickListener(v -> showKeyboardScreen(null, null));
        kbRow.addView(kb);
        LinearLayout mirror = new LinearLayout(this);
        mirror.setOrientation(LinearLayout.HORIZONTAL);
        mirror.setGravity(Gravity.CENTER);
        GradientDrawable mirrorBg = new GradientDrawable();
        mirrorBg.setColor(Color.TRANSPARENT);
        mirrorBg.setCornerRadius(dp(24));
        mirrorBg.setStroke(dp(1), Color.rgb(0x66, 0x66, 0x6a));
        mirror.setBackground(mirrorBg);
        mirror.setPadding(dp(18), dp(9), dp(18), dp(9));
        TextView mirrorText = new TextView(this);
        mirrorText.setText("🖥  Layar");
        mirrorText.setTextColor(Color.WHITE);
        mirrorText.setTextSize(15);
        mirror.addView(mirrorText);
        mirror.setOnClickListener(v -> {
            if (deviceIp == null) { toast("Pilih STB dulu"); return; }
            android.content.Intent intent = new android.content.Intent(
                    this, MirrorActivity.class);
                mirrorWasOpen = true;
            intent.putExtra("host", deviceIp);
            startActivity(intent);
        });
        LinearLayout.LayoutParams mirrorLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        mirrorLp.leftMargin = dp(10);
        kbRow.addView(mirror, mirrorLp);
        LinearLayout.LayoutParams kbRowLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        kbRowLp.topMargin = dp(10);
        root.addView(kbRow, kbRowLp);

        // D-pad
        DpadView dpad = new DpadView(this);
        final int[] dpadKeys = {KEY_UP, KEY_DOWN, KEY_LEFT, KEY_RIGHT, KEY_CENTER};
        dpad.setListener(new DpadView.Listener() {
            private long downAt;
            private boolean longSent;
            private int currentKey;
            private final Runnable longPress = () -> {
                longSent = true;
                sendKey(currentKey, TvClient.DIR_START_LONG);
            };

            public void onZoneDown(int zone) {
                currentKey = dpadKeys[zone];
                downAt = System.currentTimeMillis();
                longSent = false;
                dpad.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP);
                ui.postDelayed(longPress, 450);
            }

            public void onZoneUp(int zone) {
                ui.removeCallbacks(longPress);
                if (longSent) sendKey(currentKey, TvClient.DIR_END_LONG);
                else sendKey(currentKey, TvClient.DIR_SHORT);
            }
        });
        // Rewind / Play-Pause / Fast-forward row (above D-pad)
        LinearLayout mediaRow = new LinearLayout(this);
        mediaRow.setOrientation(LinearLayout.HORIZONTAL);
        IconButton rewind = new IconButton(this, IconButton.REWIND, true);
        bindKey(rewind, KEY_LEFT);
        mediaRow.addView(rewind, new LinearLayout.LayoutParams(0, dp(56), 1f));
        IconButton playPause = new IconButton(this, IconButton.PLAY_PAUSE, true);
        bindKey(playPause, KEY_PLAY_PAUSE);
        LinearLayout.LayoutParams ppLp = new LinearLayout.LayoutParams(0, dp(56), 1.2f);
        ppLp.leftMargin = dp(12);
        ppLp.rightMargin = dp(12);
        mediaRow.addView(playPause, ppLp);
        IconButton fastForward = new IconButton(this, IconButton.FAST_FORWARD, true);
        bindKey(fastForward, KEY_RIGHT);
        mediaRow.addView(fastForward, new LinearLayout.LayoutParams(0, dp(56), 1f));
        LinearLayout.LayoutParams mediaLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        mediaLp.topMargin = dp(14);
        root.addView(mediaRow, mediaLp);

        LinearLayout dpadRow = new LinearLayout(this);
        dpadRow.setGravity(Gravity.CENTER);
        int dpadSize = Math.min(getResources().getDisplayMetrics().widthPixels - dp(48), dp(360));
        dpadRow.addView(dpad, new LinearLayout.LayoutParams(dpadSize, dpadSize));
        LinearLayout.LayoutParams dpadLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        dpadLp.topMargin = dp(18);
        root.addView(dpadRow, dpadLp);

        // Back / Home / Mic row
        LinearLayout row1 = new LinearLayout(this);
        row1.setOrientation(LinearLayout.HORIZONTAL);
        row1.setGravity(Gravity.CENTER_VERTICAL);
        IconButton back = new IconButton(this, IconButton.BACK, false);
        bindKey(back, KEY_BACK);
        row1.addView(back, new LinearLayout.LayoutParams(dp(84), dp(84)));
        IconButton home = new IconButton(this, IconButton.HOME, true);
        bindKey(home, KEY_HOME);
        LinearLayout.LayoutParams homeLp = new LinearLayout.LayoutParams(0, dp(84), 1f);
        homeLp.leftMargin = dp(16);
        homeLp.rightMargin = dp(16);
        row1.addView(home, homeLp);
        micButton = new IconButton(this, IconButton.MIC, false);
        bindMic(micButton);
        row1.addView(micButton, new LinearLayout.LayoutParams(dp(84), dp(84)));
        LinearLayout.LayoutParams row1Lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        row1Lp.topMargin = dp(20);
        root.addView(row1, row1Lp);

        TextView micHint = new TextView(this);
        micHint.setText("Tahan tombol mic untuk bicara (voice)");
        micHint.setTextColor(Color.rgb(0x99, 0x99, 0x9e));
        micHint.setTextSize(12);
        micHint.setGravity(Gravity.CENTER);
        micHint.setPadding(0, dp(6), 0, 0);
        root.addView(micHint);

        // Mute / Vol- / Vol+ row
        LinearLayout row2 = new LinearLayout(this);
        row2.setOrientation(LinearLayout.HORIZONTAL);
        IconButton mute = new IconButton(this, IconButton.MUTE, true);
        bindKey(mute, KEY_MUTE);
        row2.addView(mute, new LinearLayout.LayoutParams(0, dp(64), 0.8f));
        IconButton volDown = new IconButton(this, IconButton.VOL_DOWN, true);
        bindKey(volDown, KEY_VOL_DOWN);
        LinearLayout.LayoutParams vdLp = new LinearLayout.LayoutParams(0, dp(64), 1f);
        vdLp.leftMargin = dp(12);
        row2.addView(volDown, vdLp);
        IconButton volUp = new IconButton(this, IconButton.VOL_UP, true);
        bindKey(volUp, KEY_VOL_UP);
        LinearLayout.LayoutParams vuLp = new LinearLayout.LayoutParams(0, dp(64), 1f);
        vuLp.leftMargin = dp(12);
        row2.addView(volUp, vuLp);
        LinearLayout.LayoutParams row2Lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        row2Lp.topMargin = dp(14);
        root.addView(row2, row2Lp);

        // Exit: fully quit the app (service, notification, connections)
        LinearLayout exitRow = new LinearLayout(this);
        exitRow.setGravity(Gravity.CENTER);
        TextView exitButton = new TextView(this);
        exitButton.setText("✕  Exit");
        exitButton.setTextColor(Color.rgb(0xff, 0x8a, 0x80));
        exitButton.setTextSize(15);
        exitButton.setGravity(Gravity.CENTER);
        GradientDrawable exitBg = new GradientDrawable();
        exitBg.setColor(Color.TRANSPARENT);
        exitBg.setCornerRadius(dp(24));
        exitBg.setStroke(dp(1), Color.rgb(0x8a, 0x4a, 0x44));
        exitButton.setBackground(exitBg);
        exitButton.setPadding(dp(28), dp(10), dp(28), dp(10));
        exitButton.setOnClickListener(v -> exitApp());
        exitRow.addView(exitButton);
        LinearLayout.LayoutParams exitLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        exitLp.topMargin = dp(18);
        exitLp.bottomMargin = dp(6);
        root.addView(exitRow, exitLp);

        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        scroll.addView(root);
        mainView = scroll;
        setContentView(scroll);
    }

    /** Tap = SHORT, hold = START_LONG/END_LONG (repeat handled by TV). */
    private void bindKey(View view, int keyCode) {
        view.setOnTouchListener(new View.OnTouchListener() {
            private boolean longSent;
            private final Runnable longPress = () -> {
                longSent = true;
                sendKey(keyCode, TvClient.DIR_START_LONG);
            };

            @Override
            public boolean onTouch(View v, MotionEvent e) {
                switch (e.getActionMasked()) {
                    case MotionEvent.ACTION_DOWN:
                        v.setPressed(true);
                        v.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP);
                        longSent = false;
                        ui.postDelayed(longPress, 450);
                        return true;
                    case MotionEvent.ACTION_UP:
                    case MotionEvent.ACTION_CANCEL:
                        v.setPressed(false);
                        ui.removeCallbacks(longPress);
                        if (e.getActionMasked() == MotionEvent.ACTION_UP) {
                            sendKey(keyCode, longSent ? TvClient.DIR_END_LONG : TvClient.DIR_SHORT);
                        } else if (longSent) {
                            sendKey(keyCode, TvClient.DIR_END_LONG);
                        }
                        return true;
                    default:
                        return true;
                }
            }
        });
    }

    @Override
    protected void onResume() {
        super.onResume();
        // Back from the mirror: go straight to the D-pad, even if the TV
        // text field auto-opened the keyboard screen behind the mirror.
        if (mirrorWasOpen) {
            mirrorWasOpen = false;
            // The TV field may still be active; don't bounce back to the
            // keyboard screen right after closing the mirror.
            ignoreKeyboardUntil = System.currentTimeMillis() + 15000;
            if (keyboardOpen) hideKeyboardScreen();
        }
        if (!keyboardOpen) {
            android.view.inputmethod.InputMethodManager imm =
                    (android.view.inputmethod.InputMethodManager)
                            getSystemService(INPUT_METHOD_SERVICE);
            View focus = getCurrentFocus();
            if (imm != null && focus != null)
                imm.hideSoftInputFromWindow(focus.getWindowToken(), 0);
            if (mainView != null) mainView.requestFocus();
        }
        foreground = true;
        // The TV drops idle remote connections while the app is in the
        // background; reconnect right away instead of showing disconnected.
        if (identity != null && deviceIp != null && adbClient == null) {
            adbClient = new AdbClient(identity, deviceIp);
            adbClient.setListener(this::toast);
            adbClient.warmUp();
        }
        if (!pairingInProgress && identity != null && deviceIp != null
                && (client == null || !client.isReady())) {
            connecting = false;
            lastConnectAt = 0;
            ui.removeCallbacks(reconnectTask);
            ui.post(reconnectTask);
        }
        ui.removeCallbacks(watchdogTask);
        ui.postDelayed(watchdogTask, 1500);
    }

    @Override
    protected void onPause() {
        foreground = false;
        super.onPause();
    }

    private void sendKey(int keyCode, int direction) {
        // Remote protocol is fastest; ADB only while it is reconnecting.
        if (remoteConnected && client != null && client.isReady()) {
            client.sendKey(keyCode, direction);
            return;
        }
        if (identity != null && deviceIp != null) {
            if (adbClient == null) {
                adbClient = new AdbClient(identity, deviceIp);
                adbClient.setListener(this::toast);
            }
            if (direction == TvClient.DIR_START_LONG) adbClient.sendKeyEvent(keyCode, true);
            else if (direction == TvClient.DIR_SHORT) adbClient.sendKeyEvent(keyCode, false);
        }
    }

    private void setStatus(String s) {
        ui.post(() -> {
            statusLabel.setText(s);
            if (reconnectButton != null) {
                boolean disconnected = s != null && (s.startsWith("Terputus")
                        || s.startsWith("Koneksi terputus") || s.startsWith("Tidak bisa"));
                reconnectButton.setVisibility(disconnected ? View.VISIBLE : View.GONE);
            }
        });
    }

    private void toast(String s) {
        ui.post(() -> Toast.makeText(this, s, Toast.LENGTH_SHORT).show());
    }

    // ------------------------------------------------------------- connection

    private void autoConnect() {
        if (identity != null && deviceIp != null && adbClient == null) {
            adbClient = new AdbClient(identity, deviceIp);
            adbClient.setListener(this::toast);
            adbClient.warmUp();
        }
        if (deviceIp != null) {
            connectRemote(deviceIp, deviceName);
        } else {
            setStatus("Ketuk nama STB untuk memilih perangkat");
            showDevicePicker();
        }
    }

    private void newClient(String ip) {
        if (client != null) client.close();
        final int gen = ++clientGen;
        client = new TvClient(identity, ip, new TvClient.Listener() {
            private boolean stale() { return gen != clientGen; }
            public void onStatus(String st) { if (!stale()) MainActivity.this.onStatus(st); }
            public void onPairingCodeNeeded() { if (!stale()) MainActivity.this.onPairingCodeNeeded(); }
            public void onPaired() { if (!stale()) MainActivity.this.onPaired(); }
            public void onConnected(String info) { if (!stale()) MainActivity.this.onConnected(info); }
            public void onDisconnected(String r) { if (!stale()) MainActivity.this.onDisconnected(r); }
            public void onVoiceReady(int id) { if (!stale()) MainActivity.this.onVoiceReady(id); }
            public void onVoiceFailed(String r) { if (!stale()) MainActivity.this.onVoiceFailed(r); }
            public void onKeyboardRequested(String v, String l) { if (!stale()) MainActivity.this.onKeyboardRequested(v, l); }
        });
    }

    private void connectRemote(String ip, String name) {
        if (pairingInProgress) return;
        if (connecting && ip.equals(deviceIp)
                && System.currentTimeMillis() - lastConnectAt < 8000) return;
        connecting = true;
        lastConnectAt = System.currentTimeMillis();
        deviceIp = ip;
        deviceName = name;
        deviceLabel.setText(name);
        prefs.edit().putString("ip", ip).putString("name", name).apply();
        newClient(ip);
        client.connectRemote();
    }

    private void startPairing(String ip, String name) {
      try {
        deviceIp = ip;
        deviceName = name;
        deviceLabel.setText(name);
        prefs.edit().putString("ip", ip).putString("name", name).apply();
        pairingInProgress = true;
        ui.removeCallbacks(reconnectTask);
        newClient(ip);
        client.startPairing();
      } catch (Throwable e) {
        pairingInProgress = false;
        toast("Pairing error: " + TvClient.describe(e));
      }
    }

    @Override
    public void onStatus(String status) {
        setStatus(status);
    }

    @Override
    public void onPairingCodeNeeded() {
        ui.post(this::showPairingCodeDialog);
    }

    @Override
    public void onPaired() {
        pairingInProgress = false;
        prefs.edit().putString("pairedIp", deviceIp).apply();
        ui.post(() -> {
            setStatus("Pairing berhasil, menghubungkan…");
            connectRemote(deviceIp, deviceName);
        });
    }

    @Override
    public void onConnected(String deviceInfo) {
        remoteConnected = true;
        connecting = false;
        try { startForegroundService(new Intent(this, KeepAliveService.class)); } catch (Throwable ignored) {}
        reconnectAttempts = 0;
        if (deviceIp != null) prefs.edit().putString("pairedIp", deviceIp).apply();
        ui.removeCallbacks(reconnectTask);
        setStatus("Terhubung" + (deviceInfo == null || deviceInfo.isEmpty() ? "" : " • " + deviceInfo));
    }

    @Override
    public void onDisconnected(String reason) {
        remoteConnected = false;
        connecting = false;
        boolean wasPairing = pairingInProgress;
        pairingInProgress = false;
        ui.post(() -> {
            setStatus(reason);
            if (isFinishing() || isDestroyed()) return;
            if (!wasPairing && deviceIp != null) {
                // Already paired: keep retrying quietly while app is open.
                long delay = reconnectAttempts++ == 0 ? 0L : Math.min(2000L, 300L << Math.min(reconnectAttempts, 3));
                setStatus("Terputus, menghubungkan ulang…");
                ui.removeCallbacks(reconnectTask);
                ui.postDelayed(reconnectTask, delay);
            } else if (!wasPairing && deviceIp != null
                    && !deviceIp.equals(prefs.getString("pairedIp", null))) {
                new AlertDialog.Builder(this)
                        .setTitle("Belum pairing")
                        .setMessage("STB menolak koneksi, kemungkinan aplikasi ini belum "
                                + "di-pairing. Mulai pairing sekarang? Kode akan muncul di layar STB.")
                        .setPositiveButton("Pairing", (d, w) -> startPairing(deviceIp, deviceName))
                        .setNegativeButton("Nanti", null)
                        .show();
            }
        });
    }

    @Override
    public void onKeyboardRequested(String value, String label) {
        // TV focused a text field: open the live keyboard like Google TV does.
        ui.post(() -> {
            if (client != null && client.isReady() && !keyboardOpen && !mirrorWasOpen
                    && System.currentTimeMillis() > ignoreKeyboardUntil) {
                showKeyboardScreen(value, label);
            }
        });
    }

    // ---------------------------------------------------------------- picker

    private void showDevicePicker() {
        if (identity == null) {
            toast("Menyiapkan identitas…");
            return;
        }
        LinearLayout layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.VERTICAL);
        layout.setPadding(dp(20), dp(10), dp(20), dp(10));
        TextView hint = new TextView(this);
        hint.setText("Mencari STB di Wi-Fi yang sama…");
        layout.addView(hint);
        pickerList = new LinearLayout(this);
        pickerList.setOrientation(LinearLayout.VERTICAL);
        layout.addView(pickerList);

        EditText ipInput = new EditText(this);
        ipInput.setHint("IP manual, contoh 192.168.1.21");
        ipInput.setInputType(InputType.TYPE_CLASS_TEXT);
        ipInput.setText(deviceIp != null ? deviceIp : "192.168.1.21");
        layout.addView(ipInput);

        pickerDialog = new AlertDialog.Builder(this)
                .setTitle("Pilih STB")
                .setView(layout)
                .setPositiveButton("Hubungkan IP ini", (d, w) -> {
                    String ip = ipInput.getText().toString().trim();
                    if (!ip.isEmpty()) connectOrPair(ip, "STB " + ip);
                })
                .setNeutralButton("Pairing IP ini", (d, w) -> {
                    String ip = ipInput.getText().toString().trim();
                    if (!ip.isEmpty()) startPairing(ip, "STB " + ip);
                })
                .setNegativeButton("Batal", null)
                .setOnDismissListener(d -> stopDiscovery())
                .show();
        refreshPickerList();
        startDiscovery();
    }

    private void connectOrPair(String ip, String name) {
        if (ip.equals(prefs.getString("pairedIp", null))) connectRemote(ip, name);
        else startPairing(ip, name);
    }

    private void refreshPickerList() {
        if (pickerList == null) return;
        pickerList.removeAllViews();
        if (foundDevices.isEmpty()) {
            TextView none = new TextView(this);
            none.setText("Belum ketemu. Pastikan STB menyala dan satu Wi-Fi, "
                    + "atau masukkan IP manual di bawah.");
            none.setPadding(0, dp(8), 0, dp(8));
            pickerList.addView(none);
            return;
        }
        for (Map.Entry<String, String> e : foundDevices.entrySet()) {
            Button b = new Button(this);
            b.setText(e.getKey() + "  (" + e.getValue() + ")");
            b.setAllCaps(false);
            b.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
            b.setOnClickListener(v -> {
                if (pickerDialog != null) pickerDialog.dismiss();
                connectOrPair(e.getValue(), e.getKey());
            });
            pickerList.addView(b);
        }
    }

    private void startDiscovery() {
        try {
            WifiManager wifi = (WifiManager) getApplicationContext()
                    .getSystemService(Context.WIFI_SERVICE);
            if (wifi != null) {
                multicastLock = wifi.createMulticastLock("stb-remote");
                multicastLock.setReferenceCounted(false);
                multicastLock.acquire();
            }
            nsd = (NsdManager) getSystemService(Context.NSD_SERVICE);
            discoveryListener = new NsdManager.DiscoveryListener() {
                public void onDiscoveryStarted(String type) {}
                public void onDiscoveryStopped(String type) {}
                public void onStartDiscoveryFailed(String type, int error) {}
                public void onStopDiscoveryFailed(String type, int error) {}
                public void onServiceLost(NsdServiceInfo info) {}
                public void onServiceFound(NsdServiceInfo info) {
                    nsd.resolveService(info, new NsdManager.ResolveListener() {
                        public void onResolveFailed(NsdServiceInfo i, int error) {}
                        public void onServiceResolved(NsdServiceInfo i) {
                            InetAddress host = i.getHost();
                            if (host == null) return;
                            String name = i.getServiceName();
                            ui.post(() -> {
                                foundDevices.put(name, host.getHostAddress());
                                refreshPickerList();
                            });
                        }
                    });
                }
            };
            nsd.discoverServices("_androidtvremote2._tcp",
                    NsdManager.PROTOCOL_DNS_SD, discoveryListener);
        } catch (Exception e) {
            setStatus("Discovery gagal: " + TvClient.describe(e));
        }
    }

    private void stopDiscovery() {
        try {
            if (nsd != null && discoveryListener != null) {
                nsd.stopServiceDiscovery(discoveryListener);
            }
        } catch (Exception ignored) {}
        discoveryListener = null;
        try {
            if (multicastLock != null && multicastLock.isHeld()) multicastLock.release();
        } catch (Exception ignored) {}
        multicastLock = null;
    }

    // ---------------------------------------------------------------- dialogs

    private void showPairingCodeDialog() {
        if (isFinishing() || isDestroyed()) return;
        EditText code = new EditText(this);
        code.setHint("Kode 6 karakter di layar STB");
        code.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS);
        code.setGravity(Gravity.CENTER);
        code.setTextSize(22);
        new AlertDialog.Builder(this)
                .setTitle("Masukkan kode pairing")
                .setMessage("Kode ditampilkan di layar STB/TV.")
                .setView(code)
                .setCancelable(false)
                .setPositiveButton("Pairing", (d, w) -> {
                    String err = client != null
                            ? client.submitPairingCode(code.getText().toString()) : "Tidak terhubung";
                    if (err != null) {
                        toast(err);
                        showPairingCodeDialog();
                    } else {
                        setStatus("Memverifikasi kode…");
                    }
                })
                .setNegativeButton("Batal", (d, w) -> {
                    pairingInProgress = false;
                    if (client != null) client.close();
                    setStatus("Pairing dibatalkan");
                })
                .show();
    }

    /**
     * Full-screen live keyboard like the Google TV app: every keystroke is
     * synced to the STB immediately, no "send text" button.
     */
    private void showKeyboardScreen(String tvValue, String tvLabel) {
        if (client == null || !client.isReady()) {
            toast("Belum terhubung ke STB");
            return;
        }
        if (keyboardView == null) buildKeyboardView();
        keyboardOpen = true;
        keyboardDeviceLabel.setText(deviceName);
        String initial = tvValue != null ? tvValue : client.imeFieldValue();
        String label = tvLabel != null && !tvLabel.isEmpty() ? tvLabel : client.imeFieldLabel();
        keyboardInput.setHint(label != null && !label.isEmpty() ? label : "Telusuri");
        suppressWatcher = true;
        keyboardInput.setText(initial == null ? "" : initial);
        keyboardInput.setSelection(keyboardInput.getText().length());
        lastSyncedText = keyboardInput.getText().toString();
        suppressWatcher = false;
        setContentView(keyboardView);
        keyboardInput.requestFocus();
        ui.postDelayed(() -> {
            InputMethodManager imm = (InputMethodManager) getSystemService(Context.INPUT_METHOD_SERVICE);
            if (imm != null) imm.showSoftInput(keyboardInput, InputMethodManager.SHOW_IMPLICIT);
        }, 150);
    }

    private void hideKeyboardScreen() {
        keyboardOpen = false;
        InputMethodManager imm = (InputMethodManager) getSystemService(Context.INPUT_METHOD_SERVICE);
        if (imm != null && keyboardInput != null) {
            imm.hideSoftInputFromWindow(keyboardInput.getWindowToken(), 0);
        }
        if (mainView != null) setContentView(mainView);
    }

    @Override
    public void onBackPressed() {
        if (keyboardOpen) hideKeyboardScreen();
        else super.onBackPressed();
    }

    private void buildKeyboardView() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Color.rgb(0x2b, 0x2b, 0x2e));
        root.setPadding(dp(18), dp(14), dp(18), dp(18));

        LinearLayout top = new LinearLayout(this);
        top.setOrientation(LinearLayout.HORIZONTAL);
        top.setGravity(Gravity.CENTER_VERTICAL);
        IconButton close = new IconButton(this, IconButton.CLOSE, false);
        close.setOnClickListener(v -> hideKeyboardScreen());
        top.addView(close, new LinearLayout.LayoutParams(dp(52), dp(52)));

        LinearLayout pill = new LinearLayout(this);
        pill.setOrientation(LinearLayout.HORIZONTAL);
        pill.setGravity(Gravity.CENTER);
        GradientDrawable pillBg = new GradientDrawable();
        pillBg.setColor(Color.rgb(0x8f, 0xe3, 0xa8));
        pillBg.setCornerRadius(dp(26));
        pill.setBackground(pillBg);
        pill.setPadding(dp(16), 0, dp(16), 0);
        TextView tvIcon = new TextView(this);
        tvIcon.setText("\u25a3  ");
        tvIcon.setTextColor(Color.rgb(0x1c, 0x3a, 0x26));
        tvIcon.setTextSize(16);
        pill.addView(tvIcon);
        keyboardDeviceLabel = new TextView(this);
        keyboardDeviceLabel.setText(deviceName);
        keyboardDeviceLabel.setTextColor(Color.rgb(0x1c, 0x3a, 0x26));
        keyboardDeviceLabel.setTextSize(16);
        pill.addView(keyboardDeviceLabel);
        LinearLayout.LayoutParams pillLp = new LinearLayout.LayoutParams(0, dp(52), 1f);
        pillLp.leftMargin = dp(14);
        pillLp.rightMargin = dp(14);
        top.addView(pill, pillLp);

        IconButton power = new IconButton(this, IconButton.POWER, false);
        bindKey(power, KEY_POWER);
        top.addView(power, new LinearLayout.LayoutParams(dp(52), dp(52)));
        root.addView(top);

        keyboardInput = new EditText(this);
        keyboardInput.setHint("Telusuri");
        keyboardInput.setHintTextColor(Color.rgb(0x8a, 0x8a, 0x8e));
        keyboardInput.setTextColor(Color.WHITE);
        keyboardInput.setTextSize(28);
        keyboardInput.setBackgroundColor(Color.TRANSPARENT);
        keyboardInput.setSingleLine(true);
        keyboardInput.setImeOptions(EditorInfo.IME_ACTION_SEARCH);
        keyboardInput.setInputType(InputType.TYPE_CLASS_TEXT);
        LinearLayout.LayoutParams inputLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        inputLp.topMargin = dp(28);
        root.addView(keyboardInput, inputLp);

        TextView hint = new TextView(this);
        hint.setText("Ketik saja, langsung muncul di STB");
        hint.setTextColor(Color.rgb(0x99, 0x99, 0x9e));
        hint.setTextSize(13);
        root.addView(hint);

        View spacer = new View(this);
        root.addView(spacer, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));

        LinearLayout switchRow = new LinearLayout(this);
        switchRow.setGravity(Gravity.CENTER);
        TextView switchBtn = new TextView(this);
        switchBtn.setText("Switch to navigation");
        switchBtn.setTextColor(Color.WHITE);
        switchBtn.setTextSize(15);
        switchBtn.setGravity(Gravity.CENTER);
        GradientDrawable switchBg = new GradientDrawable();
        switchBg.setColor(Color.TRANSPARENT);
        switchBg.setCornerRadius(dp(24));
        switchBg.setStroke(dp(1), Color.rgb(0x66, 0x66, 0x6a));
        switchBtn.setBackground(switchBg);
        switchBtn.setPadding(dp(22), dp(10), dp(22), dp(10));
        switchBtn.setOnClickListener(v -> hideKeyboardScreen());
        switchRow.addView(switchBtn);
        root.addView(switchRow);

        keyboardInput.addTextChangedListener(new TextWatcher() {
            public void beforeTextChanged(CharSequence cs, int a, int b, int c) {}
            public void onTextChanged(CharSequence cs, int a, int b, int c) {}
            public void afterTextChanged(Editable e) {
                if (suppressWatcher || client == null) return;
                String now = e.toString();
                client.sendLiveEdit(lastSyncedText, now);
                lastSyncedText = now;
            }
        });
        keyboardInput.setOnEditorActionListener((v, actionId, event) -> {
            if (actionId == EditorInfo.IME_ACTION_SEARCH
                    || actionId == EditorInfo.IME_ACTION_DONE
                    || (event != null && event.getKeyCode() == KeyEvent.KEYCODE_ENTER
                            && event.getAction() == KeyEvent.ACTION_DOWN)) {
                sendKey(KEY_ENTER, TvClient.DIR_SHORT);
                hideKeyboardScreen();
                return true;
            }
            return false;
        });
        keyboardView = root;
    }

    // ------------------------------------------------------------------ voice

    private void bindMic(View view) {
        view.setOnTouchListener((v, e) -> {
            switch (e.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    v.setPressed(true);
                    v.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP);
                    micHeld = true;
                    startVoiceFlow();
                    return true;
                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_CANCEL:
                    v.setPressed(false);
                    micHeld = false;
                    stopRecording(false);
                    if (client != null) client.endVoice();
                    micButton.setActive(false);
                    return true;
                default:
                    return true;
            }
        });
    }

    private void startVoiceFlow() {
        if (client == null || !client.isReady()) {
            toast("Belum terhubung ke STB");
            return;
        }
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO)
                != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, REQ_RECORD);
            toast("Izinkan mikrofon dulu, lalu tahan mic lagi");
            return;
        }
        setStatus("Membuka voice di STB…");
        client.startVoice();
    }

    @Override
    public void onVoiceReady(int sessionId) {
        ui.post(() -> {
            if (!micHeld) {
                if (client != null) client.endVoice();
                return;
            }
            micButton.setActive(true);
            setStatus("Mendengarkan… lepas tombol mic kalau selesai");
            startRecording();
        });
    }

    @Override
    public void onVoiceFailed(String reason) {
        ui.post(() -> {
            micButton.setActive(false);
            setStatus(reason);
            toast(reason);
        });
    }

    private void startRecording() {
        if (recording) return;
        int sampleRate = 8000;
        int minBuf = AudioRecord.getMinBufferSize(sampleRate,
                AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
        if (minBuf <= 0) {
            onVoiceFailed("Mikrofon tidak tersedia");
            return;
        }
        try {
            audioRecord = new AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION,
                    sampleRate, AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT, Math.max(minBuf, 16384));
        } catch (SecurityException e) {
            onVoiceFailed("Izin mikrofon ditolak");
            return;
        }
        if (audioRecord.getState() != AudioRecord.STATE_INITIALIZED) {
            onVoiceFailed("Mikrofon gagal dibuka");
            return;
        }
        recording = true;
        audioRecord.startRecording();
        recordThread = new Thread(() -> {
            byte[] chunk = new byte[8192]; // 0.512 s of 8 kHz PCM16 mono
            int filled = 0;
            while (recording) {
                int n = audioRecord.read(chunk, filled, chunk.length - filled);
                if (n > 0) {
                    filled += n;
                    if (filled == chunk.length) {
                        if (client != null) client.sendVoiceChunk(chunk, filled);
                        filled = 0;
                    }
                } else if (n < 0) {
                    break;
                }
            }
            if (filled > 0 && client != null) client.sendVoiceChunk(chunk, filled);
        }, "voice-record");
        recordThread.start();
    }

    private void stopRecording(boolean endSession) {
        recording = false;
        if (audioRecord != null) {
            try { audioRecord.stop(); } catch (Exception ignored) {}
            audioRecord.release();
            audioRecord = null;
        }
        if (recordThread != null) {
            try { recordThread.join(600); } catch (InterruptedException ignored) {}
            recordThread = null;
        }
        if (endSession && client != null) client.endVoice();
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] results) {
        super.onRequestPermissionsResult(requestCode, permissions, results);
        if (requestCode == REQ_RECORD && results.length > 0
                && results[0] == PackageManager.PERMISSION_GRANTED) {
            toast("Mikrofon diizinkan. Tahan tombol mic untuk bicara.");
        }
    }
}
