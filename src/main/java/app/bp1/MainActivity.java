package app.bp1;

import android.Manifest;
import android.app.Activity;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothSocket;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.text.InputType;
import android.view.View;
import android.view.ViewGroup;
import android.graphics.Typeface;
import android.widget.ArrayAdapter;
import android.widget.EditText;
import android.widget.GridLayout;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.Spinner;
import android.widget.Switch;
import android.widget.TextView;
import android.app.AlertDialog;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.reflect.Method;
import java.text.SimpleDateFormat;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Date;
import java.util.Deque;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * BP1 Control: controller for Baseus Bass BP1 Pro earbuds.
 *
 * The control protocol comes from github.com/ryann-g/bp1pro-linux (MIT, see
 * LICENSE.txt). One RFCOMM/SPP client link carries hex frames (BA.. send,
 * AA.. reply). All Bluetooth work runs on a background executor and a reader
 * thread; UI updates always go through the main-thread Handler.
 */
public class MainActivity extends Activity {

    private static final int REQ_PERMISSIONS = 1;
    private static final long POLL_MS = 4000;
    private static final int LOW_BATTERY = 25;
    private static final int REARM_BATTERY = 35;
    private static final String SPP_UUID = "00001101-0000-1000-8000-00805F9B34FB";
    /** 0 = standard SPP UUID, others = raw RFCOMM channels (1 is live-verified). */
    private static final int[] CHANNELS = {0, 1, 2, 3, 8};
    private static final int MAX_LOG_LINES = 200;
    private static final String PREFS = "bp1";
    private static final String CHANNEL_BATTERY = "battery";

    private Handler ui;
    private ExecutorService io;
    private SharedPreferences prefs;
    private final SimpleDateFormat timeFormat = new SimpleDateFormat("HH:mm:ss", Locale.US);

    // ---- connection state ------------------------------------------------
    private final Object socketLock = new Object();
    private volatile BluetoothSocket socket;
    private volatile BluetoothSocket connectingSocket;
    private final AtomicInteger generation = new AtomicInteger();
    private volatile boolean connecting;
    /** True while the user wants the link up (auto-connect, reconnect). */
    private volatile boolean wanted;
    private volatile boolean destroyed;
    private boolean hasConnectedOnce;

    // ---- views -----------------------------------------------------------
    private TextView tvStatus, btnConnect;
    private final TextView[] batteryViews = new TextView[3];
    private final ProgressBar[] batteryBars = new ProgressBar[3];
    private View tabSound, tabEqualizer, tabControls;
    private View pageSound, pageEqualizer, pageControls;
    private TextView[] ancChips, spatialChips, eqChips;
    private TextView[] dynamicChips, dynamicLevelChips;
    private TextView tvStrengthLabel, tvDynamicLevel;
    private View rowDynamicLevel;
    private Switch swBass, swLdac;
    private SeekBar seekStrength;
    private SeekBar[] bandSeek;
    private TextView[] bandLabels;
    private Switch swInEar, swGame;
    private Spinner spClick, spSide, spAction;
    private int[] actionIds = Bp1Protocol.GESTURE_IDS;
    private String[] actionNames = Bp1Protocol.GESTURE_NAMES;
    private TextView tvGestures, tvLog;
    private ScrollView logScroll;
    private TextView fontPoppins, fontDmSans;

    // ---- state mirrored from earbud replies ------------------------------
    private int ancMode = -1;
    private int ancLevel = -1;
    private int spatialMode = -1;
    private int pendingEq = -1;
    private int pendingSpatial = -1;
    /** Last confirmed sound-effect state: -1 unknown, 0 off, 1 on. */
    private int bassOn = -1;
    private int ldacOn = -1;
    /** Dynamic sound mode 0..2 and level 1..3, mirrored from AA91/AA92. */
    private int dynamicMode = -1;
    private int dynamicLevel = -1;
    private int pendingBass = -1;
    private int pendingLdac = -1;
    private int pendingDynamic = -1;
    private int pendingDynamicLevel = -1;
    private boolean pendingAncQuery;
    private boolean pendingGesture;
    private int pendingGestureClick = -1;
    private int pendingGestureSide = -1;
    private String pendingGestureAction = "";
    private Runnable pendingGestureTimeout;
    private final boolean[] batteryWarned = new boolean[3];

    private String baseStatus = "Not connected";
    private final Deque<String> logLines = new ArrayDeque<>();
    private final StringBuilder logBuilder = new StringBuilder();

    // ---- runnables -------------------------------------------------------
    private final Runnable restoreStatus = new Runnable() {
        @Override
        public void run() {
            if (destroyed || tvStatus == null) return;
            tvStatus.setText(baseStatus);
            tvStatus.setTextColor(getColor(R.color.dim));
        }
    };

    /**
     * Poll every 4 s: ask ANC state while connected, or reconnect when the
     * link dropped and the user still wants it. Battery pushes (AA02/AA27)
     * arrive unsolicited on the same link and are drained by the reader.
     */
    private final Runnable poll = new Runnable() {
        @Override
        public void run() {
            if (destroyed) return;
            if (socket == null && wanted && !connecting) {
                connect();
            } else if (socket != null) {
                sendRaw("BA33", false);
            }
            ui.postDelayed(this, POLL_MS);
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        prefs = getSharedPreferences(PREFS, MODE_PRIVATE);
        ui = new Handler(Looper.getMainLooper());
        io = Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "bp1-io");
            t.setDaemon(true);
            return t;
        });
        wanted = prefs.getBoolean("auto", false);

        setContentView(R.layout.activity_main);
        bindViews();
        setupTabs();
        setupSoundPage();
        setupEqualizerPage();
        setupControlsPage();
        applyFont(findViewById(android.R.id.content));
        applyChipFonts();

        NotificationManager nm = getSystemService(NotificationManager.class);
        if (nm != null) {
            nm.createNotificationChannel(new NotificationChannel(
                    CHANNEL_BATTERY, getString(R.string.battery_channel),
                    NotificationManager.IMPORTANCE_DEFAULT));
        }

        resetStateUi();
        setDisconnectedUi(null);

        requestNeededPermissions();
        if (wanted && hasBtPermission()) {
            connect();
        }
        ui.post(poll);
    }

    @Override
    protected void onDestroy() {
        destroyed = true;
        wanted = false;
        generation.incrementAndGet();
        connecting = false;
        ui.removeCallbacksAndMessages(null);
        BluetoothSocket a, b;
        synchronized (socketLock) {
            a = socket;
            socket = null;
        }
        b = connectingSocket;
        connectingSocket = null;
        closeQuietly(a);
        closeQuietly(b);
        io.shutdownNow();
        super.onDestroy();
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode != REQ_PERMISSIONS) return;
        if (hasBtPermission()) {
            if (wanted && socket == null && !connecting) {
                connect();
            } else if (socket == null) {
                restoreStatus.run();
            }
        } else {
            showMessage(getString(R.string.permission_needed));
        }
    }

    // ======================================================================
    // View setup
    // ======================================================================

    private void bindViews() {
        tvStatus = findViewById(R.id.tvStatus);
        btnConnect = findViewById(R.id.btnConnect);
        batteryViews[0] = findViewById(R.id.tvLeft);
        batteryViews[1] = findViewById(R.id.tvRight);
        batteryViews[2] = findViewById(R.id.tvCase);
        batteryBars[0] = findViewById(R.id.pbLeft);
        batteryBars[1] = findViewById(R.id.pbRight);
        batteryBars[2] = findViewById(R.id.pbCase);
        tabSound = findViewById(R.id.tabSound);
        tabEqualizer = findViewById(R.id.tabEqualizer);
        tabControls = findViewById(R.id.tabControls);
        pageSound = findViewById(R.id.pageSound);
        pageEqualizer = findViewById(R.id.pageEqualizer);
        pageControls = findViewById(R.id.pageControls);
        tvStrengthLabel = findViewById(R.id.tvStrengthLabel);
        seekStrength = findViewById(R.id.seekStrength);
        swInEar = findViewById(R.id.swInEar);
        swGame = findViewById(R.id.swGame);
        swBass = findViewById(R.id.swBass);
        swLdac = findViewById(R.id.swLdac);
        tvDynamicLevel = findViewById(R.id.tvDynamicLevel);
        rowDynamicLevel = findViewById(R.id.rowDynamicLevel);
        spClick = findViewById(R.id.spClick);
        spSide = findViewById(R.id.spSide);
        spAction = findViewById(R.id.spAction);
        tvGestures = findViewById(R.id.tvGestures);
        tvLog = findViewById(R.id.tvLog);
        logScroll = findViewById(R.id.logScroll);
        fontPoppins = findViewById(R.id.fontPoppins);
        fontDmSans = findViewById(R.id.fontDmSans);
        btnConnect.setOnClickListener(v -> {
            if (connecting || socket != null) userDisconnect();
            else userConnect();
        });
    }

    private void setupTabs() {
        tabSound.setOnClickListener(v -> selectTab(0));
        tabEqualizer.setOnClickListener(v -> selectTab(1));
        tabControls.setOnClickListener(v -> selectTab(2));
        selectTab(0);
    }

    private void selectTab(int index) {
        tabSound.setSelected(index == 0);
        tabEqualizer.setSelected(index == 1);
        tabControls.setSelected(index == 2);
        pageSound.setVisibility(index == 0 ? View.VISIBLE : View.GONE);
        pageEqualizer.setVisibility(index == 1 ? View.VISIBLE : View.GONE);
        pageControls.setVisibility(index == 2 ? View.VISIBLE : View.GONE);
    }

    private void setupSoundPage() {
        ancChips = new TextView[]{
                findViewById(R.id.chipAncOff),
                findViewById(R.id.chipAncCancel),
                findViewById(R.id.chipAncTransparent)
        };
        for (int i = 0; i < ancChips.length; i++) {
            final int mode = i;
            ancChips[i].setOnClickListener(v -> onAncChip(mode));
        }

        spatialChips = new TextView[]{
                findViewById(R.id.chipSpatialOff),
                findViewById(R.id.chipSpatialMusic),
                findViewById(R.id.chipSpatialCinema)
        };
        for (int i = 0; i < spatialChips.length; i++) {
            final int mode = i;
            spatialChips[i].setOnClickListener(v -> onSpatialChip(mode));
        }

        swBass.setOnClickListener(v -> onBassTapped());
        swLdac.setOnClickListener(v -> onLdacTapped());

        dynamicChips = new TextView[]{
                findViewById(R.id.chipDynamicOff),
                findViewById(R.id.chipDynamicBass),
                findViewById(R.id.chipDynamicBalance)
        };
        for (int i = 0; i < dynamicChips.length; i++) {
            final int mode = i;
            dynamicChips[i].setOnClickListener(v -> onDynamicChip(mode));
        }

        dynamicLevelChips = new TextView[]{
                findViewById(R.id.chipDynLevel1),
                findViewById(R.id.chipDynLevel2),
                findViewById(R.id.chipDynLevel3)
        };
        for (int i = 0; i < dynamicLevelChips.length; i++) {
            final int level = i + 1;
            dynamicLevelChips[i].setOnClickListener(v -> onDynamicLevelChip(level));
        }

        seekStrength.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
                if (fromUser) {
                    tvStrengthLabel.setText(getString(R.string.strength_value, progress));
                }
            }

            @Override
            public void onStartTrackingTouch(SeekBar seekBar) {
            }

            @Override
            public void onStopTrackingTouch(SeekBar seekBar) {
                int progress = seekBar.getProgress();
                if (!isConnected()) {
                    revertStrength();
                    showMessage(getString(R.string.connect_first));
                    return;
                }
                pendingAncQuery = true;
                sendRaw("BA3401" + Bp1Protocol.hex2(progress), true);
            }
        });
    }

    private void setupEqualizerPage() {
        GridLayout grid = findViewById(R.id.presetGrid);
        eqChips = new TextView[8];
        for (int i = 0; i < 8; i++) {
            final int n = i;
            TextView chip = (TextView) getLayoutInflater().inflate(R.layout.item_chip, grid, false);
            chip.setText(prefs.getString("eq" + i, getString(R.string.preset_default, i)));
            chip.setOnClickListener(v -> onEqChip(n));
            chip.setOnLongClickListener(v -> {
                renamePreset(n);
                return true;
            });
            GridLayout.LayoutParams lp = new GridLayout.LayoutParams();
            lp.width = 0;
            lp.height = dp(46);
            lp.columnSpec = GridLayout.spec(i % 2, 1f);
            lp.rowSpec = GridLayout.spec(i / 2);
            lp.setMargins(dp(3), dp(4), dp(3), dp(4));
            grid.addView(chip, lp);
            eqChips[i] = chip;
        }

        LinearLayout bandList = findViewById(R.id.bandList);
        bandSeek = new SeekBar[8];
        bandLabels = new TextView[8];
        for (int i = 0; i < 8; i++) {
            final int n = i;
            View row = getLayoutInflater().inflate(R.layout.item_band, bandList, false);
            bandLabels[i] = row.findViewById(R.id.tvBand);
            bandSeek[i] = row.findViewById(R.id.seekBand);
            bandSeek[i].setMax(Bp1Protocol.BAND_MAX_DB - Bp1Protocol.BAND_MIN_DB);
            int saved = clamp(prefs.getInt("band" + i, -Bp1Protocol.BAND_MIN_DB),
                    0, Bp1Protocol.BAND_MAX_DB - Bp1Protocol.BAND_MIN_DB);
            bandSeek[i].setProgress(saved);
            updateBandLabel(i, saved);
            bandSeek[i].setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
                @Override
                public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
                    updateBandLabel(n, progress);
                    if (fromUser) {
                        prefs.edit().putInt("band" + n, progress).apply();
                    }
                }

                @Override
                public void onStartTrackingTouch(SeekBar seekBar) {
                }

                @Override
                public void onStopTrackingTouch(SeekBar seekBar) {
                }
            });
            bandList.addView(row);
        }

        findViewById(R.id.btnUploadEq).setOnClickListener(v -> uploadCustomEq());
    }

    private void setupControlsPage() {
        swInEar.setOnClickListener(v -> onSwitchTapped(swInEar, "BA26"));
        swGame.setOnClickListener(v -> onSwitchTapped(swGame, "BA24"));

        setupSpinner(spClick, Bp1Protocol.CLICK_NAMES, R.layout.item_spinner_tap,
                getString(R.string.gesture_click));
        setupSpinner(spSide, Bp1Protocol.SIDE_NAMES, R.layout.item_spinner_side,
                getString(R.string.gesture_side));
        setupSpinner(spAction, actionNames, R.layout.item_spinner_action,
                getString(R.string.gesture_action));
        spClick.setOnItemSelectedListener(new android.widget.AdapterView.OnItemSelectedListener() {
            @Override public void onItemSelected(android.widget.AdapterView<?> parent, View view, int pos, long id) {
                refreshActionSpinner();
            }
            @Override public void onNothingSelected(android.widget.AdapterView<?> parent) { }
        });
        refreshActionSpinner();

        findViewById(R.id.btnSaveGesture).setOnClickListener(v -> saveGesture());
        findViewById(R.id.btnClearLog).setOnClickListener(v -> {
            logLines.clear();
            renderLog();
        });
        fontPoppins.setOnClickListener(v -> selectFont("poppins"));
        fontDmSans.setOnClickListener(v -> selectFont("dm_sans"));
        updateFontChips();
        showGestures();
    }

    private void selectFont(String name) {
        prefs.edit().putString("font", name).apply();
        applyFont(findViewById(android.R.id.content));
        applyChipFonts();
        updateFontChips();
    }

    private void updateFontChips() {
        boolean poppins = "poppins".equals(prefs.getString("font", "poppins"));
        fontPoppins.setSelected(poppins);
        fontDmSans.setSelected(!poppins);
    }

    private int selectedFontRes() {
        return "dm_sans".equals(prefs.getString("font", "poppins"))
                ? R.font.dm_sans : R.font.poppins;
    }

    private Typeface selectedTypeface(int weight, boolean italic) {
        Typeface base = getResources().getFont(selectedFontRes());
        return Typeface.create(base, weight, italic);
    }

    private void applyFont(View root) {
        if (root == tvLog) return;
        if (root instanceof TextView) {
            TextView tv = (TextView) root;
            Typeface old = tv.getTypeface();
            int style = (old != null) ? old.getStyle() : Typeface.NORMAL;
            boolean italic = (style & Typeface.ITALIC) != 0;
            int weight = (style & Typeface.BOLD) != 0 ? 700 : 400;
            tv.setTypeface(selectedTypeface(weight, italic));
        }
        if (root instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) root;
            for (int i = 0; i < g.getChildCount(); i++) {
                applyFont(g.getChildAt(i));
            }
        }
    }

    private void applyChipFonts() {
        if (tabSound instanceof TextView) {
            ((TextView) tabSound).setTypeface(selectedTypeface(500, false));
        }
        if (tabEqualizer instanceof TextView) {
            ((TextView) tabEqualizer).setTypeface(selectedTypeface(500, false));
        }
        if (tabControls instanceof TextView) {
            ((TextView) tabControls).setTypeface(selectedTypeface(500, false));
        }
        TextView[][] iconGroups = {ancChips, spatialChips, dynamicChips};
        for (TextView[] group : iconGroups) {
            if (group == null) continue;
            for (TextView tv : group) {
                if (tv != null) tv.setTypeface(selectedTypeface(500, false));
            }
        }
        fontPoppins.setTypeface(selectedTypeface(500, false));
        fontDmSans.setTypeface(selectedTypeface(500, false));
    }

    private void refreshActionSpinner() {
        int click = spClick.getSelectedItemPosition();
        if (click < 0) click = 0;
        // Single tap accepts only None and Play / pause; other taps accept the full BP1 Pro list.
        if (click == 0) {
            actionIds = new int[]{0, 1};
            actionNames = new String[]{Bp1Protocol.GESTURE_NAMES[0], Bp1Protocol.GESTURE_NAMES[1]};
        } else {
            actionIds = new int[]{0, 1, 6, 2, 3, 4, 8, 9};
            actionNames = new String[]{Bp1Protocol.GESTURE_NAMES[0], Bp1Protocol.GESTURE_NAMES[1],
                    Bp1Protocol.GESTURE_NAMES[6], Bp1Protocol.GESTURE_NAMES[2],
                    Bp1Protocol.GESTURE_NAMES[3], Bp1Protocol.GESTURE_NAMES[4],
                    Bp1Protocol.GESTURE_NAMES[8], Bp1Protocol.GESTURE_NAMES[9]};
        }
        setupSpinner(spAction, actionNames, R.layout.item_spinner_action,
                getString(R.string.gesture_action));
    }

    private void setupSpinner(Spinner spinner, String[] items, int itemLayout, String label) {
        ArrayAdapter<String> adapter = new ArrayAdapter<>(this, itemLayout, items);
        adapter.setDropDownViewResource(R.layout.item_spinner_dropdown);
        spinner.setAdapter(adapter);
        spinner.setContentDescription(label);
        spinner.setTooltipText(label);
    }

    // ======================================================================
    // Connection handling
    // ======================================================================

    private boolean isConnected() {
        return socket != null;
    }

    private boolean hasBtPermission() {
        return checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT)
                == PackageManager.PERMISSION_GRANTED;
    }

    private void requestNeededPermissions() {
        List<String> missing = new ArrayList<>();
        if (!hasBtPermission()) missing.add(Manifest.permission.BLUETOOTH_CONNECT);
        if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED) {
            missing.add(Manifest.permission.POST_NOTIFICATIONS);
        }
        if (!missing.isEmpty()) {
            requestPermissions(missing.toArray(new String[0]), REQ_PERMISSIONS);
        }
    }

    private void userConnect() {
        if (!hasBtPermission()) {
            showMessage(getString(R.string.permission_needed));
            requestNeededPermissions();
            return;
        }
        wanted = true;
        prefs.edit().putBoolean("auto", true).apply();
        connect();
    }

    private void userDisconnect() {
        wanted = false;
        prefs.edit().putBoolean("auto", false).apply();
        generation.incrementAndGet();
        connecting = false;
        BluetoothSocket a, b;
        synchronized (socketLock) {
            a = socket;
            socket = null;
        }
        b = connectingSocket;
        connectingSocket = null;
        closeQuietly(a);
        closeQuietly(b);
        resetStateUi();
        setDisconnectedUi(null);
    }

    /** Starts a connection attempt on the IO executor (UI thread only). */
    private void connect() {
        if (destroyed || connecting || socket != null || !wanted) return;
        if (!hasBtPermission()) {
            requestNeededPermissions();
            return;
        }
        final int gen = generation.incrementAndGet();
        connecting = true;
        setConnectingUi();
        io.execute(() -> doConnect(gen));
    }

    private void doConnect(int gen) {
        try {
            BluetoothManager bm = getSystemService(BluetoothManager.class);
            BluetoothAdapter adapter = bm != null ? bm.getAdapter() : null;
            if (adapter == null) {
                finishConnectFail(gen, getString(R.string.no_bluetooth));
                return;
            }
            if (!adapter.isEnabled()) {
                finishConnectFail(gen, getString(R.string.bluetooth_off));
                return;
            }
            BluetoothDevice buds = findBuds(adapter);
            if (buds == null) {
                finishConnectFail(gen, getString(R.string.no_paired_device));
                return;
            }
            String name = safeName(buds);
            if (name == null || name.trim().isEmpty()) name = "BP1 Pro";

            for (int attempt = 0; attempt < CHANNELS.length; attempt++) {
                if (stale(gen)) return;
                if (attempt > 0) sleepQuietly(250);
                BluetoothSocket s = null;
                try {
                    s = openSocket(buds, CHANNELS[attempt]);
                    if (s == null) continue;
                    connectingSocket = s;
                    s.connect();
                    if (stale(gen)) {
                        closeQuietly(s);
                        return;
                    }

                    // Probe the control channel: BA33 must be answered by AA33.
                    OutputStream out = s.getOutputStream();
                    out.write(Bp1Protocol.ancQuery());
                    out.flush();
                    InputStream in = s.getInputStream();
                    Bp1Protocol.StreamParser parser = new Bp1Protocol.StreamParser();
                    List<byte[]> received = new ArrayList<>();
                    boolean answered = false;
                    long deadline = SystemClock.elapsedRealtime() + 1600;
                    byte[] buf = new byte[256];
                    while (SystemClock.elapsedRealtime() < deadline) {
                        if (stale(gen)) {
                            closeQuietly(s);
                            return;
                        }
                        int avail = in.available();
                        if (avail > 0) {
                            int n = in.read(buf, 0, Math.min(avail, buf.length));
                            if (n < 0) break;
                            parser.feed(buf, 0, n);
                            for (byte[] f : parser.drain()) {
                                received.add(f);
                                if (f.length >= 2 && (f[0] & 0xFF) == 0xAA
                                        && (f[1] & 0xFF) == 0x33) {
                                    answered = true;
                                }
                            }
                        }
                        if (answered) break;
                        sleepQuietly(40);
                    }
                    if (!answered) throw new IOException("no control reply");

                    synchronized (socketLock) {
                        if (stale(gen)) {
                            closeQuietly(s);
                            return;
                        }
                        socket = s;
                        connectingSocket = null;
                    }
                    final String connectedName = name;
                    ui.post(() -> {
                        if (destroyed || gen != generation.get()) return;
                        setConnectedUi(connectedName);
                    });
                    // Deliver the battery/state frames that came with the probe.
                    for (byte[] f : received) onFrame(f);

                    final BluetoothSocket live = s;
                    Thread reader = new Thread(() -> readLoop(live), "bp1-read");
                    reader.setDaemon(true);
                    reader.start();

                    // Ask for the current state of each feature.
                    for (String query : new String[]{"BA33", "BA25", "BA23", "BA42", "BA53", "BA74", "BA91",
                            Bp1Protocol.toHex(Bp1Protocol.gestureQuery(0)),
                            Bp1Protocol.toHex(Bp1Protocol.gestureQuery(1)),
                            Bp1Protocol.toHex(Bp1Protocol.gestureQuery(2)),
                            Bp1Protocol.toHex(Bp1Protocol.gestureQuery(3))}) {
                        if (stale(gen)) return;
                        writeBytes(s, Bp1Protocol.hex(query));
                        sleepQuietly(150);
                    }
                    return;
                } catch (Throwable e) {
                    if (connectingSocket == s) connectingSocket = null;
                    closeQuietly(s);
                    if (stale(gen)) return;
                }
            }
            finishConnectFail(gen, getString(R.string.connect_failed));
        } catch (Throwable t) {
            finishConnectFail(gen, getString(R.string.connect_failed));
        }
    }

    private boolean stale(int gen) {
        return destroyed || gen != generation.get() || !wanted;
    }

    private void finishConnectFail(int gen, String message) {
        if (destroyed || gen != generation.get()) return;
        connecting = false;
        // Do not retry forever when the first attempt never worked; the user
        // can tap Connect again once the earbuds are ready.
        if (!hasConnectedOnce) {
            wanted = false;
            prefs.edit().putBoolean("auto", false).apply();
        }
        ui.post(() -> {
            if (destroyed || gen != generation.get()) return;
            resetStateUi();
            setDisconnectedUi(message);
        });
    }

    private BluetoothDevice findBuds(BluetoothAdapter adapter) {
        try {
            Set<BluetoothDevice> bonded = adapter.getBondedDevices();
            if (bonded == null) return null;
            BluetoothDevice fallback = null;
            for (BluetoothDevice d : bonded) {
                String n = safeName(d);
                if (n == null) continue;
                String lower = n.toLowerCase(Locale.US);
                if (lower.contains("bp1")) return d;
                if (fallback == null && lower.contains("baseus")) fallback = d;
            }
            return fallback;
        } catch (SecurityException e) {
            return null;
        }
    }

    private String safeName(BluetoothDevice d) {
        try {
            return d.getName();
        } catch (SecurityException e) {
            return null;
        }
    }

    private BluetoothSocket openSocket(BluetoothDevice device, int channel) throws IOException {
        if (channel == 0) {
            return device.createRfcommSocketToServiceRecord(UUID.fromString(SPP_UUID));
        }
        try {
            Method m = BluetoothDevice.class.getMethod("createRfcommSocket", int.class);
            Object sock = m.invoke(device, channel);
            if (sock instanceof BluetoothSocket) return (BluetoothSocket) sock;
        } catch (Throwable ignored) {
            // Hidden-API reflection unavailable: the SPP UUID channel was
            // already tried, so skip the extra channel.
        }
        return null;
    }

    /** Reader loop: parse replies off the main thread and post UI updates. */
    private void readLoop(BluetoothSocket s) {
        Bp1Protocol.StreamParser parser = new Bp1Protocol.StreamParser();
        byte[] buf = new byte[256];
        try {
            InputStream in = s.getInputStream();
            while (!destroyed) {
                int n = in.read(buf);
                if (n < 0) break;
                parser.feed(buf, 0, n);
                for (byte[] frame : parser.drain()) onFrame(frame);
            }
        } catch (IOException | RuntimeException ignored) {
            // Socket closed or link dropped.
        }
        linkLost(s, null);
    }

    private void linkLost(BluetoothSocket s, String message) {
        boolean lost = false;
        synchronized (socketLock) {
            if (socket == s) {
                socket = null;
                lost = true;
            }
        }
        closeQuietly(s);
        if (!lost) return;
        final String msg = message;
        ui.post(() -> {
            if (destroyed) return;
            resetStateUi();
            setDisconnectedUi(msg != null ? msg : getString(R.string.disconnected));
            if (wanted) {
                // Reconnect on the next poll tick without stacking poll loops.
                ui.removeCallbacks(poll);
                ui.postDelayed(poll, 800);
            }
        });
    }

    private static void closeQuietly(BluetoothSocket s) {
        if (s == null) return;
        try {
            s.close();
        } catch (IOException ignored) {
        }
    }

    private static void sleepQuietly(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    // ======================================================================
    // Sending frames
    // ======================================================================

    /** Sends a hex frame on the IO executor. Returns false when not connected. */
    private boolean sendRaw(String hex, boolean log) {
        if (destroyed) return false;
        final BluetoothSocket s = socket;
        if (s == null) {
            if (log) showMessage(getString(R.string.connect_first));
            return false;
        }
        if (log) appendLog("TX " + hex);
        final byte[] data = Bp1Protocol.hex(hex);
        try {
            io.execute(() -> writeBytes(s, data));
            return true;
        } catch (RuntimeException e) {
            return false;
        }
    }

    private void writeBytes(BluetoothSocket s, byte[] data) {
        try {
            OutputStream out = s.getOutputStream();
            out.write(data);
            out.flush();
        } catch (IOException e) {
            linkLost(s, getString(R.string.write_failed));
        }
    }

    // ======================================================================
    // Reply handling (main thread)
    // ======================================================================

    private void onFrame(byte[] frame) {
        if (destroyed) return;
        ui.post(() -> applyFrame(frame));
    }

    private void applyFrame(byte[] f) {
        if (destroyed || socket == null || f.length < 3) return;
        int type = Bp1Protocol.type(f);
        int v = Bp1Protocol.byteAt(f, 2);
        String desc = Bp1Protocol.describe(f);
        appendLog("RX " + Bp1Protocol.toHex(f) + (desc.equals("frame") ? "" : "  (" + desc + ")"));

        switch (type) {
            case 0x02: // AA02 <left> 00 <right> 01
                if (f.length >= 6) {
                    battery(0, f[2] & 0xFF);
                    battery(1, f[4] & 0xFF);
                }
                break;
            case 0x27: // AA27 <case>
                battery(2, v);
                break;
            case 0x33: // AA33 <anc mode> <level>
                if (f.length >= 4) {
                    ancMode = v;
                    ancLevel = f[3] & 0xFF;
                    applyAncState();
                }
                break;
            case 0x34:
                handleAncAck(v);
                break;
            case 0x30:
                handleEqAck(v);
                break;
            case 0x42:
                spatialMode = v;
                selectChip(spatialChips, v);
                break;
            case 0x43:
                handleSpatialAck(v);
                break;
            case 0x53: // AA53 <bass on/off> [<level>]
                if (v == 0 || v == 1) {
                    bassOn = v;
                    swBass.setChecked(v == 1);
                }
                break;
            case 0x54:
                handleBassAck(v);
                break;
            case 0x74: // AA74 <ldac on/off>
                if (v == 0 || v == 1) {
                    ldacOn = v;
                    swLdac.setChecked(v == 1);
                }
                break;
            case 0x75:
                handleLdacAck(v);
                break;
            case 0x91: // AA91 <dynamic mode> [<level>]
                handleDynamicState(f);
                break;
            case 0x92:
                handleDynamicAck(v);
                break;
            case 0x21: // AA21 <click op> <fL> <fR> gesture query reply
                handleGestureState(f);
                break;
            case 0x22: // AA22 <ack> [<op> <fL> <fR>] gesture set reply; ack at byte 2
                handleGestureAck(Bp1Protocol.byteAt(f, 2));
                break;
            case 0x23:
                if (v == 0 || v == 1) swGame.setChecked(v == 1);
                break;
            case 0x24:
                if (v == 0x01) showMessage(getString(R.string.setting_saved,
                        getString(R.string.game_mode), swGame.isChecked() ? "on" : "off"));
                break;
            case 0x25:
                if (v == 0 || v == 1) swInEar.setChecked(v == 1);
                break;
            case 0x26:
                if (v == 0x01) showMessage(getString(R.string.setting_saved,
                        getString(R.string.in_ear), swInEar.isChecked() ? "on" : "off"));
                break;
            case 0x35:
                showMessage(v == 0x01 ? getString(R.string.wear_detected)
                        : getString(R.string.wear_removed));
                break;
            default:
                break;
        }
    }

    private void battery(int index, int value) {
        if (value < 0 || value > 100 || index < 0 || index >= 3) return;
        TextView view = batteryViews[index];
        view.setText(getString(R.string.percent, value));
        view.setTextColor(getColor(value <= 20 ? R.color.danger : R.color.text));
        ProgressBar bar = batteryBars[index];
        if (bar != null) {
            bar.setVisibility(View.VISIBLE);
            bar.setProgress(value);
            bar.setProgressTintList(android.content.res.ColorStateList.valueOf(
                    getColor(value <= 20 ? R.color.danger : R.color.accent)));
        }

        if (value >= REARM_BATTERY) batteryWarned[index] = false;
        if (value > 0 && value <= LOW_BATTERY && !batteryWarned[index]) {
            batteryWarned[index] = true;
            notifyLowBattery(index, value);
        }
    }

    private void notifyLowBattery(int index, int value) {
        if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED) {
            return;
        }
        NotificationManager nm = getSystemService(NotificationManager.class);
        if (nm == null) return;
        String[] names = {getString(R.string.left_bud), getString(R.string.right_bud),
                getString(R.string.case_label)};
        Intent intent = new Intent(this, MainActivity.class);
        PendingIntent pi = PendingIntent.getActivity(this, 0, intent,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        Notification n = new Notification.Builder(this, CHANNEL_BATTERY)
                .setSmallIcon(android.R.drawable.ic_lock_idle_low_battery)
                .setContentTitle(getString(R.string.battery_low_title, names[index]))
                .setContentText(getString(R.string.battery_low_text, value))
                .setContentIntent(pi)
                .setAutoCancel(true)
                .build();
        nm.notify(index, n);
    }

    private void applyAncState() {
        selectChip(ancChips, ancMode);
        if (ancLevel >= 0 && ancLevel <= 100) {
            setStrengthSilently(ancLevel);
        }
        tvStrengthLabel.setText(strengthText());
    }

    private String strengthText() {
        if (ancLevel < 0) return getString(R.string.strength_unknown);
        if (ancLevel <= 100) return getString(R.string.strength_value, ancLevel);
        if (ancLevel == Bp1Protocol.UNSET) return getString(R.string.strength_auto);
        if (ancLevel <= 103) {
            return getString(R.string.strength_preset,
                    Bp1Protocol.ANC_PRESET_NAMES[ancLevel - 101]);
        }
        return getString(R.string.strength_other, ancLevel);
    }

    private void setStrengthSilently(int value) {
        seekStrength.setProgress(clamp(value, 0, 100));
    }

    /** Puts the slider back to the last strength the earbuds confirmed. */
    private void revertStrength() {
        if (ancLevel >= 0 && ancLevel <= 100) {
            setStrengthSilently(ancLevel);
        } else {
            setStrengthSilently(0);
        }
        tvStrengthLabel.setText(strengthText());
    }

    private void onAncChip(int mode) {
        if (!isConnected()) {
            showMessage(getString(R.string.connect_first));
            return;
        }
        int level = (mode == Bp1Protocol.ANC_CANCEL && ancLevel >= 0 && ancLevel <= 100)
                ? ancLevel : Bp1Protocol.UNSET;
        pendingAncQuery = true;
        sendRaw(Bp1Protocol.toHex(Bp1Protocol.ancSet(mode, level)), true);
    }

    private void handleAncAck(int code) {
        if (code == 0x01) {
            if (pendingAncQuery) {
                pendingAncQuery = false;
                sendRaw("BA33", true);
            }
            showMessage(getString(R.string.anc_updated));
        } else {
            pendingAncQuery = false;
            revertStrength();
            showMessage(getString(R.string.anc_prefix, Bp1Protocol.ancAckText(code)));
        }
    }

    private void onEqChip(int index) {
        if (!isConnected()) {
            showMessage(getString(R.string.connect_first));
            return;
        }
        pendingEq = index;
        sendRaw(Bp1Protocol.toHex(Bp1Protocol.eqSelect(index)), true);
    }

    private void handleEqAck(int value) {
        if (value == 0x0C) {
            pendingEq = -1;
            showMessage(getString(R.string.eq_needs_both_buds));
        } else if (value == 0x0D) {
            pendingEq = -1;
            showMessage(getString(R.string.eq_in_call));
        } else if (value == 0x00) {
            pendingEq = -1;
            showMessage(getString(R.string.eq_failed));
        } else if (value == Bp1Protocol.EQ_CUSTOM_SLOT) {
            pendingEq = -1;
            selectChip(eqChips, -1);
            showMessage(getString(R.string.eq_custom_applied));
        } else if (value >= 0 && value < eqChips.length) {
            pendingEq = -1;
            selectChip(eqChips, value);
            showMessage(getString(R.string.eq_selected, eqChips[value].getText()));
        }
    }

    private void onSpatialChip(int mode) {
        if (!isConnected()) {
            showMessage(getString(R.string.connect_first));
            return;
        }
        pendingSpatial = mode;
        sendRaw(Bp1Protocol.toHex(Bp1Protocol.spatialSet(mode)), true);
    }

    private void handleSpatialAck(int code) {
        int requested = pendingSpatial;
        pendingSpatial = -1;
        if (code == 0x01) {
            if (requested >= 0) {
                spatialMode = requested;
                selectChip(spatialChips, requested);
                showMessage(getString(R.string.spatial_set, Bp1Protocol.spatialName(requested)));
            }
        } else if (code == 0x00 || code == 0x02) {
            spatialMode = code;
            selectChip(spatialChips, code);
        } else {
            showMessage(getString(R.string.spatial_prefix, Bp1Protocol.spatialAckText(code)));
        }
    }

    private void onBassTapped() {
        boolean on = swBass.isChecked();
        if (!isConnected()) {
            swBass.setChecked(bassOn == 1);
            showMessage(getString(R.string.connect_first));
            return;
        }
        pendingBass = on ? 1 : 0;
        sendRaw(Bp1Protocol.toHex(Bp1Protocol.bassSet(on)), true);
    }

    private void handleBassAck(int code) {
        int requested = pendingBass;
        pendingBass = -1;
        if (code == 0x01) {
            if (requested >= 0) {
                bassOn = requested;
                swBass.setChecked(bassOn == 1);
                showMessage(getString(R.string.setting_saved,
                        getString(R.string.bass_boost), bassOn == 1 ? "on" : "off"));
                sendRaw("BA53", true);
            }
        } else {
            swBass.setChecked(bassOn == 1);
            showMessage(getString(R.string.bass_prefix, Bp1Protocol.setAckText(code)));
        }
    }

    private void onLdacTapped() {
        boolean on = swLdac.isChecked();
        if (!isConnected()) {
            swLdac.setChecked(ldacOn == 1);
            showMessage(getString(R.string.connect_first));
            return;
        }
        pendingLdac = on ? 1 : 0;
        sendRaw(Bp1Protocol.toHex(Bp1Protocol.ldacSet(on)), true);
    }

    private void handleLdacAck(int code) {
        int requested = pendingLdac;
        pendingLdac = -1;
        if (code == 0x01) {
            if (requested >= 0) {
                ldacOn = requested;
                swLdac.setChecked(ldacOn == 1);
                showMessage(getString(R.string.setting_saved,
                        getString(R.string.ldac), ldacOn == 1 ? "on" : "off"));
                sendRaw("BA74", true);
            }
        } else {
            swLdac.setChecked(ldacOn == 1);
            showMessage(getString(R.string.ldac_prefix, Bp1Protocol.setAckText(code)));
        }
    }

    private void onDynamicChip(int mode) {
        if (!isConnected()) {
            updateDynamicUi();
            showMessage(getString(R.string.connect_first));
            return;
        }
        int level = mode == Bp1Protocol.DYNAMIC_BASS
                ? (dynamicLevel >= 1 ? dynamicLevel : 1) : 0;
        try {
            pendingDynamic = mode;
            pendingDynamicLevel = level;
            sendRaw(Bp1Protocol.toHex(Bp1Protocol.dynamicSet(mode, level)), true);
        } catch (IllegalArgumentException e) {
            pendingDynamic = -1;
            pendingDynamicLevel = -1;
            showMessage(e.getMessage());
        }
    }

    private void onDynamicLevelChip(int level) {
        if (!isConnected()) {
            updateDynamicUi();
            showMessage(getString(R.string.connect_first));
            return;
        }
        if (dynamicMode != Bp1Protocol.DYNAMIC_BASS) return;
        pendingDynamic = Bp1Protocol.DYNAMIC_BASS;
        pendingDynamicLevel = level;
        sendRaw(Bp1Protocol.toHex(Bp1Protocol.dynamicBassLevel(level)), true);
    }

    private void handleDynamicState(byte[] f) {
        int mode = Bp1Protocol.byteAt(f, 2);
        if (mode < 0 || mode > 2) return;
        dynamicMode = mode;
        int level = Bp1Protocol.byteAt(f, 3);
        dynamicLevel = (level >= 0 && level <= Bp1Protocol.DYNAMIC_LEVEL_MAX) ? level : -1;
        updateDynamicUi();
    }

    private void handleDynamicAck(int code) {
        int requested = pendingDynamic;
        int requestedLevel = pendingDynamicLevel;
        pendingDynamic = -1;
        pendingDynamicLevel = -1;
        if (code == 0x01) {
            if (requested >= 0) {
                dynamicMode = requested;
                if (requested == Bp1Protocol.DYNAMIC_BASS && requestedLevel >= 1) {
                    dynamicLevel = requestedLevel;
                }
                updateDynamicUi();
                showMessage(getString(R.string.dynamic_set,
                        Bp1Protocol.dynamicName(dynamicMode)));
                sendRaw("BA91", true);
            }
        } else {
            updateDynamicUi();
            showMessage(getString(R.string.dynamic_prefix, Bp1Protocol.setAckText(code)));
        }
    }

    /** Mirrors dynamic mode, level and the level row visibility. */
    private void updateDynamicUi() {
        if (dynamicChips == null) return;
        selectChip(dynamicChips, dynamicMode);
        boolean showLevel = dynamicMode == Bp1Protocol.DYNAMIC_BASS && dynamicLevel >= 0;
        tvDynamicLevel.setVisibility(showLevel ? View.VISIBLE : View.GONE);
        rowDynamicLevel.setVisibility(showLevel ? View.VISIBLE : View.GONE);
        selectChip(dynamicLevelChips, dynamicLevel >= 1 ? dynamicLevel - 1 : -1);
    }

    private void onSwitchTapped(Switch sw, String baseCommand) {
        boolean on = sw.isChecked();
        if (!isConnected()) {
            sw.setChecked(!on);
            showMessage(getString(R.string.connect_first));
            return;
        }
        sendRaw(baseCommand + (on ? "01" : "00"), true);
    }

    private void uploadCustomEq() {
        if (!isConnected()) {
            showMessage(getString(R.string.connect_first));
            return;
        }
        int[] gains = new int[8];
        for (int i = 0; i < 8; i++) {
            gains[i] = bandSeek[i].getProgress() + Bp1Protocol.BAND_MIN_DB;
        }
        try {
            byte[] frame = Bp1Protocol.eqCustom(gains, Bp1Protocol.EQ_CUSTOM_SLOT);
            pendingEq = Bp1Protocol.EQ_CUSTOM_SLOT;
            sendRaw(Bp1Protocol.toHex(frame), true);
            showMessage(getString(R.string.eq_uploading));
        } catch (IllegalArgumentException e) {
            showMessage(e.getMessage());
        }
    }

    private void updateBandLabel(int index, int progress) {
        int db = progress + Bp1Protocol.BAND_MIN_DB;
        String sign = db > 0 ? "+" + db : String.valueOf(db);
        bandLabels[index].setText(getString(R.string.band_label,
                Bp1Protocol.BAND_FREQS[index], sign));
    }

    private void saveGesture() {
        int click = spClick.getSelectedItemPosition();
        int side = spSide.getSelectedItemPosition();
        int action = spAction.getSelectedItemPosition();
        if (click < 0 || side < 0 || action < 0) return;
        if (!isConnected()) {
            showMessage(getString(R.string.connect_first));
            return;
        }
        int functionId = actionIds[action];
        String actionName = actionNames[action];
        if (pendingGesture) {
            showMessage(getString(R.string.gesture_saving));
            return;
        }
        try {
            byte[] frame = Bp1Protocol.gestureSet(click, functionId, side);
            pendingGesture = true;
            pendingGestureClick = click;
            pendingGestureSide = side;
            pendingGestureAction = actionName;
            sendRaw(Bp1Protocol.toHex(frame), true);
        } catch (IllegalArgumentException e) {
            pendingGesture = false;
            showMessage(e.getMessage());
            return;
        }
        if (pendingGestureTimeout != null) ui.removeCallbacks(pendingGestureTimeout);
        pendingGestureTimeout = () -> {
            if (!pendingGesture) return;
            pendingGesture = false;
            showMessage(getString(R.string.gesture_failed));
        };
        ui.postDelayed(pendingGestureTimeout, 5000);
    }

    private void handleGestureAck(int code) {
        if (!pendingGesture) return;
        if (pendingGestureTimeout != null) {
            ui.removeCallbacks(pendingGestureTimeout);
            pendingGestureTimeout = null;
        }
        int click = pendingGestureClick;
        int side = pendingGestureSide;
        String actionName = pendingGestureAction;
        pendingGesture = false;
        pendingGestureClick = -1;
        pendingGestureSide = -1;
        pendingGestureAction = "";
        if (code == 0x01) {
            SharedPreferences.Editor editor = prefs.edit();
            for (int k = 0; k < 2; k++) {
                if (side == 2 || side == k) editor.putString("g" + click + k, actionName);
            }
            editor.apply();
            showGestures();
            showMessage(getString(R.string.gesture_saved));
        } else if (code == 0x0C) {
            showMessage(getString(R.string.gesture_needs_both));
        } else if (code == 0x0D) {
            showMessage(getString(R.string.gesture_in_call));
        } else if (code == 0x00) {
            showMessage(getString(R.string.gesture_failed));
        } else {
            showMessage(getString(R.string.gesture_failed_code, code));
        }
    }

    private int clickIndexForOp(int op) {
        for (int i = 0; i < Bp1Protocol.CLICK_OPS.length; i++) {
            if (Bp1Protocol.CLICK_OPS[i] == op) return i;
        }
        return -1;
    }


    private String gestureName(int id) {
        for (int i = 0; i < Bp1Protocol.GESTURE_IDS.length; i++) {
            if (Bp1Protocol.GESTURE_IDS[i] == id) return Bp1Protocol.GESTURE_NAMES[i];
        }
        return getString(R.string.not_set);
    }

    private void handleGestureState(byte[] f) {
        if (f == null || f.length < 5) return;
        int op = f[2] & 0xFF;
        int click = clickIndexForOp(op);
        if (click < 0) return;
        int leftFunc = f[3] & 0xFF;
        int rightFunc = f[4] & 0xFF;
        SharedPreferences.Editor editor = prefs.edit();
        if (leftFunc != 0xFF) editor.putString("g" + click + 0, gestureName(leftFunc));
        if (rightFunc != 0xFF) editor.putString("g" + click + 1, gestureName(rightFunc));
        editor.apply();
        showGestures();
    }

    private void showGestures() {
        String[] taps = {getString(R.string.tap_single), getString(R.string.tap_double),
                getString(R.string.tap_triple), getString(R.string.tap_long)};
        String notSet = getString(R.string.not_set);
        StringBuilder b = new StringBuilder(getString(R.string.gestures_saved_title));
        for (int i = 0; i < 4; i++) {
            b.append('\n').append(taps[i]).append(": ")
                    .append(prefs.getString("g" + i + 0, notSet))
                    .append(" / ")
                    .append(prefs.getString("g" + i + 1, notSet));
        }
        tvGestures.setText(b);
    }

    private void renamePreset(int index) {
        EditText input = new EditText(this);
        input.setInputType(InputType.TYPE_CLASS_TEXT);
        input.setHint(R.string.rename_hint);
        input.setText(eqChips[index].getText());
        input.setTextColor(getColor(R.color.text));
        input.setHintTextColor(getColor(R.color.dim));
        int pad = dp(20);
        input.setPadding(pad, dp(8), pad, dp(8));

        new AlertDialog.Builder(this)
                .setTitle(R.string.rename_preset)
                .setView(input)
                .setPositiveButton(R.string.save, (dialog, which) -> {
                    String name = input.getText().toString().trim();
                    if (name.isEmpty()) name = getString(R.string.preset_default, index);
                    prefs.edit().putString("eq" + index, name).apply();
                    eqChips[index].setText(name);
                })
                .setNegativeButton(R.string.cancel, null)
                .show();
    }

    // ======================================================================
    // UI state helpers
    // ======================================================================

    private void setConnectingUi() {
        baseStatus = getString(R.string.connecting);
        ui.removeCallbacks(restoreStatus);
        tvStatus.setText(baseStatus);
        tvStatus.setTextColor(getColor(R.color.dim));
        setConnectButton(R.drawable.ic_close, R.string.cancel_connection);
        btnConnect.setBackgroundResource(R.drawable.bg_chip);
    }

    private void setConnectedUi(String name) {
        connecting = false;
        hasConnectedOnce = true;
        baseStatus = getString(R.string.connected_to, name);
        ui.removeCallbacks(restoreStatus);
        tvStatus.setText(baseStatus);
        tvStatus.setTextColor(getColor(R.color.dim));
        setConnectButton(R.drawable.ic_close, R.string.disconnect);
        btnConnect.setBackgroundResource(R.drawable.bg_chip);
    }

    private void setDisconnectedUi(String message) {
        connecting = false;
        baseStatus = getString(R.string.not_connected);
        ui.removeCallbacks(restoreStatus);
        tvStatus.setText(message != null ? message : baseStatus);
        tvStatus.setTextColor(getColor(message != null ? R.color.text : R.color.dim));
        setConnectButton(R.drawable.ic_bluetooth, R.string.connect);
        btnConnect.setBackgroundResource(R.drawable.bg_primary);
    }

    /** Sets the header button text, leading icon and TalkBack label together. */
    private void setConnectButton(int iconRes, int textRes) {
        btnConnect.setText(textRes);
        btnConnect.setCompoundDrawablesRelativeWithIntrinsicBounds(iconRes, 0, 0, 0);
        btnConnect.setContentDescription(getString(textRes));
        btnConnect.setTooltipText(getString(textRes));
    }

    /** Clears every mirrored state so nothing stale stays on screen. */
    private void resetStateUi() {
        ancMode = -1;
        ancLevel = -1;
        spatialMode = -1;
        pendingEq = -1;
        pendingSpatial = -1;
        pendingAncQuery = false;
        bassOn = -1;
        ldacOn = -1;
        pendingBass = -1;
        pendingLdac = -1;
        dynamicMode = -1;
        dynamicLevel = -1;
        pendingDynamic = -1;
        pendingDynamicLevel = -1;
        swBass.setChecked(false);
        swLdac.setChecked(false);
        selectChip(ancChips, -1);
        selectChip(spatialChips, -1);
        selectChip(eqChips, -1);
        updateDynamicUi();
        setStrengthSilently(50);
        tvStrengthLabel.setText(R.string.strength_unknown);
        swInEar.setChecked(false);
        swGame.setChecked(false);
        for (int i = 0; i < 3; i++) {
            batteryWarned[i] = false;
            batteryViews[i].setText(R.string.unknown_value);
            batteryViews[i].setTextColor(getColor(R.color.dim));
            if (batteryBars[i] != null) {
                batteryBars[i].setProgress(0);
                batteryBars[i].setVisibility(View.GONE);
            }
        }
    }

    private void selectChip(TextView[] chips, int index) {
        if (chips == null) return;
        for (int i = 0; i < chips.length; i++) {
            if (chips[i] != null) chips[i].setSelected(i == index);
        }
    }

    private void showMessage(String message) {
        if (destroyed || tvStatus == null || message == null) return;
        ui.removeCallbacks(restoreStatus);
        tvStatus.setText(message);
        tvStatus.setTextColor(getColor(R.color.text));
        ui.postDelayed(restoreStatus, 2800);
    }

    // ======================================================================
    // Log and small utilities
    // ======================================================================

    private void appendLog(String line) {
        if (destroyed || tvLog == null) return;
        logLines.addLast(timeFormat.format(new Date()) + "  " + line);
        while (logLines.size() > MAX_LOG_LINES) logLines.removeFirst();
        renderLog();
    }

    private void renderLog() {
        logBuilder.setLength(0);
        for (String line : logLines) {
            if (logBuilder.length() > 0) logBuilder.append('\n');
            logBuilder.append(line);
        }
        tvLog.setText(logBuilder);
        logScroll.post(() -> logScroll.fullScroll(View.FOCUS_DOWN));
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    private static int clamp(int value, int min, int max) {
        return Math.max(min, Math.min(max, value));
    }
}
