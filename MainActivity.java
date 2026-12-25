package app.bp1;

import android.Manifest;
import android.app.*;
import android.content.SharedPreferences;
import android.content.res.ColorStateList;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.view.Gravity;
import android.bluetooth.*;
import android.content.pm.PackageManager;
import android.os.*;
import android.view.View;
import android.widget.*;
import java.io.*;
import java.util.*;
import java.util.concurrent.*;

// Protocol from github.com/ryann-g/bp1pro-linux (MIT, see LICENSE.txt)
public class MainActivity extends Activity {
  private final ExecutorService io = Executors.newSingleThreadExecutor();
  private final Handler ui = new Handler(Looper.getMainLooper());
  private volatile BluetoothSocket socket;
  static final int BG = 0xFF0E1422, CARD = 0xFF1A2235, ACCENT = 0xFF5B8CFF, TEXT = 0xFFF2F5FF, DIM = 0xFF8D99B5, CHIP = 0xFF263049;
  private LinearLayout root;
  private SharedPreferences prefs;
  private TextView status, log, saved;
  private final TextView[] level = new TextView[3];
  private final boolean[] warned = new boolean[3];
  private Button[] ancChips, eqChips, spatialChips;
  private Switch inEar, game;
  private final LinearLayout[] pages = new LinearLayout[3];
  private volatile boolean wanted, busy;

  private final Runnable poll = new Runnable() {
    public void run() {
      if (socket != null) send("BA33", false);
      else if (wanted && !busy) connect();
      ui.postDelayed(this, 4000);
    }
  };

  @Override protected void onCreate(Bundle b) {
    super.onCreate(b);
    prefs = getSharedPreferences("bp1", MODE_PRIVATE);
    wanted = prefs.getBoolean("auto", false);
    getWindow().setStatusBarColor(BG);
    getWindow().setNavigationBarColor(BG);
    LinearLayout main = column();
    main.setPadding(dp(16), dp(20), dp(16), dp(20));
    ScrollView scroll = new ScrollView(this);
    scroll.setFitsSystemWindows(true);
    scroll.setBackgroundColor(BG);
    scroll.addView(main);
    setContentView(scroll);
    root = main;

    text("Bass BP1 Pro", 28, TEXT);
    status = text("Not connected", 14, DIM);
    button(root, "Connect", () -> { wanted = true; prefs.edit().putBoolean("auto", true).apply(); connect(); }, ACCENT);

    LinearLayout cells = row(card(main));
    String[] who = {"Left", "Right", "Case"};
    for (int i = 0; i < 3; i++) {
      root = column();
      cells.addView(root, new LinearLayout.LayoutParams(0, -2, 1));
      level[i] = text("–", 30, TEXT);
      level[i].setGravity(Gravity.CENTER);
      text(who[i], 13, DIM).setGravity(Gravity.CENTER);
    }

    root = main;
    LinearLayout tabs = row(main);
    Button[] tab = new Button[3];
    String[] tabNames = {"Sound", "Equaliser", "Controls"};
    for (int i = 0; i < 3; i++) {
      final int n = i;
      tab[i] = button(tabs, tabNames[i], () -> { select(tab, n); for (int k = 0; k < 3; k++) pages[k].setVisibility(k == n ? View.VISIBLE : View.GONE); }, CHIP);
    }
    for (int i = 0; i < 3; i++) {
      pages[i] = column();
      main.addView(pages[i]);
      pages[i].setVisibility(i == 0 ? View.VISIBLE : View.GONE);
    }
    select(tab, 0);

    card(pages[0]);
    title("Noise control");
    ancChips = chips(new String[]{"Off", "Cancel", "Transparent"}, i -> send("BA340" + i + "FF", true));
    text("Cancelling strength", 14, DIM);
    SeekBar strength = slider(100, 50, p -> {}, p -> send("BA3401" + hex(p), true));
    card(pages[0]);
    title("8D / spatial");
    spatialChips = chips(new String[]{"Off", "Music", "Cinema"}, i -> send("BA430" + i, true));

    card(pages[1]);
    title("Presets");
    text("Press and hold to rename", 13, DIM);
    eqChips = new Button[8];
    LinearLayout r = null;
    for (int i = 0; i < 8; i++) {
      final int n = i;
      if (i % 2 == 0) r = row(root);
      eqChips[i] = button(r, prefs.getString("eq" + i, "Preset " + i), () -> { select(eqChips, n); send("BA31" + hex(n), true); }, CHIP);
      eqChips[i].setOnLongClickListener(v -> { rename(n); return true; });
    }
    card(pages[1]);
    title("Custom (experimental)");
    int[] freq = {100, 200, 400, 800, 1000, 3000, 6000, 10000};
    SeekBar[] bands = new SeekBar[8];
    for (int i = 0; i < 8; i++) {
      final int n = i;
      TextView label = text("", 14, DIM);
      java.util.function.IntConsumer show = p -> label.setText(freq[n] + " Hz   " + (p - 12) + " dB");
      int start = prefs.getInt("band" + i, 12);
      show.accept(start);
      bands[i] = slider(24, start, show, p -> prefs.edit().putInt("band" + n, p).apply());
    }
    button(root, "Upload to earbuds", () -> {
      StringBuilder s = new StringBuilder("BA3108");
      for (int i = 0; i < 8; i++)
        s.append(le(freq[i])).append(le((bands[i].getProgress() - 12) * 10 + 120)).append(le(10)).append("0100");
      send(s.toString(), true);
    }, ACCENT);

    card(pages[2]);
    title("Switches");
    inEar = toggle("In-ear detection", "BA26");
    game = toggle("Low-latency game mode", "BA24");
    card(pages[2]);
    title("Gestures");
    Spinner click = spinner("Single tap", "Double tap", "Triple tap", "Long press");
    Spinner side = spinner("Left", "Right", "Both");
    String[] names = {"None", "Play / pause", "Previous track", "Next track", "Voice assistant",
        "Game mode", "ANC toggle", "Spatial sound", "Volume up", "Volume down", "Bass boost"};
    int[] ids = {0, 1, 2, 3, 4, 5, 6, 7, 11, 12, 13};
    Spinner action = spinner(names);
    button(root, "Save gesture", () -> {
      if (socket == null) { status.setText("Connect first"); return; }
      String[] ops = {"01", "03", "00", "04"};
      String f = hex(ids[action.getSelectedItemPosition()]);
      int c = click.getSelectedItemPosition(), sd = side.getSelectedItemPosition();
      send("BA22" + ops[c] + (sd == 1 ? "FF" : f) + (sd == 0 ? "FF" : f), true);
      SharedPreferences.Editor e = prefs.edit();
      for (int k = 0; k < 2; k++)
        if (sd == 2 || sd == k) e.putString("g" + c + k, names[action.getSelectedItemPosition()]);
      e.apply();
      showGestures();
    }, ACCENT);
    saved = text("", 14, DIM);
    showGestures();
    card(pages[2]);
    title("Log");
    log = text("", 12, DIM);
    root = main;

    getSystemService(NotificationManager.class).createNotificationChannel(
        new NotificationChannel("battery", "Low battery", NotificationManager.IMPORTANCE_DEFAULT));
    requestPermissions(new String[]{Manifest.permission.BLUETOOTH_CONNECT, "android.permission.POST_NOTIFICATIONS"}, 1);
    ui.post(poll);
  }

  private void connect() {
    if (checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) {
      status.setText("Allow Nearby devices for this app in Settings");
      return;
    }
    if (busy) return;
    busy = true;
    status.setText("Connecting…");
    io.execute(() -> {
      close();
      BluetoothAdapter a = getSystemService(BluetoothManager.class).getAdapter();
      BluetoothDevice buds = null;
      if (!a.isEnabled()) { busy = false; show("Turn Bluetooth on"); return; }
      for (BluetoothDevice d : a.getBondedDevices())
        if (d.getName() != null && d.getName().contains("BP1")) buds = d;
      if (buds == null) { busy = false; show("Pair your BP1 Pro in Android Bluetooth settings first"); return; }
      // standard serial service first, then the channels the Linux tool found
      for (int ch : new int[]{0, 1, 2, 3, 8}) {
        BluetoothSocket s = null;
        try {
          s = ch == 0
              ? buds.createRfcommSocketToServiceRecord(UUID.fromString("00001101-0000-1000-8000-00805F9B34FB"))
              : (BluetoothSocket) BluetoothDevice.class.getMethod("createRfcommSocket", int.class).invoke(buds, ch);
          s.connect();
          s.getOutputStream().write(bytes("BA33"));
          InputStream in = s.getInputStream();
          for (int t = 0; t < 30 && in.available() == 0; t++) Thread.sleep(50);
          if (in.available() == 0) throw new IOException("no reply");
          socket = s;
          busy = false;
          for (String q : new String[]{"BA23", "BA25", "BA42"}) { s.getOutputStream().write(bytes(q)); Thread.sleep(150); }
          show("Connected to " + buds.getName());
          BluetoothSocket live = s;
          new Thread(() -> read(live)).start();
          return;
        } catch (Exception e) {
          try { if (s != null) s.close(); } catch (IOException ignored) {}
        }
      }
      busy = false;
      show("Couldn't connect. Force stop the Baseus app and check the buds are on");
    });
  }

  private void read(BluetoothSocket s) {
    byte[] buf = new byte[256];
    try {
      InputStream in = s.getInputStream();
      while (true) {
        int n = in.read(buf);
        if (n < 0) break;
        byte[] got = Arrays.copyOf(buf, n);
        ui.post(() -> parse(got));
      }
    } catch (IOException ignored) {}
    if (socket == s) { socket = null; show("Disconnected"); }
  }

  private void parse(byte[] d) {
    for (int i = 0; i + 2 < d.length; i++) {
      if ((d[i] & 255) != 0xAA) continue;
      int type = d[i + 1] & 255, v = d[i + 2] & 255;
      if (type == 0x02 && i + 4 < d.length) { battery(0, v); battery(1, d[i + 4] & 255); }
      else if (type == 0x27) battery(2, v);
      else if (type == 0x33 && v < 3) { select(ancChips, v); continue; }
      else if (type == 0x42 && v < 3) select(spatialChips, v);
      else if (type == 0x23 && v < 2) game.setChecked(v == 1);
      else if (type == 0x25 && v < 2) inEar.setChecked(v == 1);
      StringBuilder h = new StringBuilder("Reply ");
      for (int j = i; j < d.length && (j == i || (d[j] & 255) != 0xAA); j++) h.append(hex(d[j] & 255));
      note(h.toString());
    }
  }

  private void battery(int i, int v) {
    if (v > 100) return;
    level[i].setText(v + "%");
    level[i].setTextColor(v <= 20 ? 0xFFFF6B6B : TEXT);
    if (v > 25) warned[i] = false;
    if (v > 0 && v <= 20 && !warned[i]) {
      warned[i] = true;
      getSystemService(NotificationManager.class).notify(i, new Notification.Builder(this, "battery")
          .setSmallIcon(android.R.drawable.ic_lock_idle_low_battery)
          .setContentTitle(new String[]{"Left earbud", "Right earbud", "Case"}[i] + " battery low")
          .setContentText(v + "% left").build());
    }
  }

  private void send(String frame, boolean logged) {
    if (socket == null) { if (logged) status.setText("Connect first"); return; }
    if (logged) note("Sent " + frame);
    io.execute(() -> {
      try { if (socket != null) socket.getOutputStream().write(bytes(frame)); }
      catch (IOException e) { close(); show("Disconnected"); }
    });
  }

  private void close() {
    BluetoothSocket s = socket;
    socket = null;
    try { if (s != null) s.close(); } catch (IOException ignored) {}
  }

  @Override protected void onDestroy() {
    ui.removeCallbacks(poll);
    close();
    io.shutdown();
    super.onDestroy();
  }

  private static String hex(int v) { return String.format("%02X", v); }
  private static String le(int v) { return hex(v & 255) + hex((v >> 8) & 255); }
  private static byte[] bytes(String h) {
    byte[] b = new byte[h.length() / 2];
    for (int i = 0; i < b.length; i++) b[i] = (byte) Integer.parseInt(h.substring(i * 2, i * 2 + 2), 16);
    return b;
  }

  private void show(String m) { ui.post(() -> status.setText(m)); }
  private void note(String m) {
    String all = m + "\n" + log.getText();
    log.setText(all.length() > 1500 ? all.substring(0, 1500) : all);
  }
  private int dp(int v) { return Math.round(v * getResources().getDisplayMetrics().density); }
  private GradientDrawable shape(int color, int radius) {
    GradientDrawable g = new GradientDrawable();
    g.setColor(color);
    g.setCornerRadius(dp(radius));
    return g;
  }
  private LinearLayout column() {
    LinearLayout c = new LinearLayout(this);
    c.setOrientation(LinearLayout.VERTICAL);
    return c;
  }
  private LinearLayout card(LinearLayout parent) {
    root = column();
    root.setBackground(shape(CARD, 24));
    root.setPadding(dp(16), dp(16), dp(16), dp(16));
    LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(-1, -2);
    p.topMargin = dp(12);
    parent.addView(root, p);
    return root;
  }
  private LinearLayout row(LinearLayout parent) {
    LinearLayout r = new LinearLayout(this);
    parent.addView(r, new LinearLayout.LayoutParams(-1, -2));
    return r;
  }
  private TextView text(String s, int size, int color) {
    TextView t = new TextView(this);
    t.setText(s);
    t.setTextSize(size);
    t.setTextColor(color);
    t.setPadding(0, dp(4), 0, dp(4));
    root.addView(t, new LinearLayout.LayoutParams(-1, -2));
    return t;
  }
  private void title(String s) { text(s, 18, TEXT).setTypeface(Typeface.DEFAULT_BOLD); }
  private Button button(LinearLayout parent, String s, Runnable action, int color) {
    Button b = new Button(this);
    b.setText(s);
    b.setAllCaps(false);
    b.setTextColor(TEXT);
    b.setBackground(shape(color, 16));
    b.setStateListAnimator(null);
    b.setOnClickListener(v -> action.run());
    boolean wide = parent.getOrientation() == LinearLayout.VERTICAL;
    LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(wide ? -1 : 0, dp(52), wide ? 0 : 1);
    p.setMargins(dp(3), dp(6), dp(3), 0);
    parent.addView(b, p);
    return b;
  }
  private Button[] chips(String[] names, java.util.function.IntConsumer pick) {
    LinearLayout r = row(root);
    Button[] all = new Button[names.length];
    for (int i = 0; i < names.length; i++) {
      final int n = i;
      all[i] = button(r, names[i], () -> { if (socket != null) select(all, n); pick.accept(n); }, CHIP);
    }
    return all;
  }
  private void select(Button[] all, int n) {
    for (int i = 0; i < all.length; i++) all[i].setBackground(shape(i == n ? ACCENT : CHIP, 16));
  }
  private SeekBar slider(int max, int start, java.util.function.IntConsumer move, java.util.function.IntConsumer done) {
    SeekBar s = new SeekBar(this);
    s.setMax(max);
    s.setProgress(start);
    s.setProgressTintList(ColorStateList.valueOf(ACCENT));
    s.setThumbTintList(ColorStateList.valueOf(ACCENT));
    s.setPadding(dp(14), dp(12), dp(14), dp(12));
    s.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
      public void onProgressChanged(SeekBar x, int p, boolean u) { move.accept(p); }
      public void onStartTrackingTouch(SeekBar x) {}
      public void onStopTrackingTouch(SeekBar x) { done.accept(x.getProgress()); }
    });
    root.addView(s, new LinearLayout.LayoutParams(-1, -2));
    return s;
  }
  private Spinner spinner(String... items) {
    Spinner s = new Spinner(this);
    s.setAdapter(new ArrayAdapter<>(this, android.R.layout.simple_spinner_dropdown_item, items));
    s.setBackground(shape(CHIP, 16));
    LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(-1, dp(52));
    p.topMargin = dp(8);
    root.addView(s, p);
    return s;
  }
  private Switch toggle(String name, String command) {
    Switch s = new Switch(this);
    s.setText(name);
    s.setTextSize(16);
    s.setTextColor(TEXT);
    s.setPadding(0, dp(12), 0, dp(12));
    s.setOnClickListener(v -> send(command + (s.isChecked() ? "01" : "00"), true));
    root.addView(s, new LinearLayout.LayoutParams(-1, -2));
    return s;
  }
  private void rename(int n) {
    EditText input = new EditText(this);
    input.setText(eqChips[n].getText());
    new AlertDialog.Builder(this).setTitle("Rename preset").setView(input)
        .setPositiveButton("Save", (d, w) -> {
          String name = input.getText().toString().trim();
          if (name.isEmpty()) name = "Preset " + n;
          prefs.edit().putString("eq" + n, name).apply();
          eqChips[n].setText(name);
        }).setNegativeButton("Cancel", null).show();
  }
  private void showGestures() {
    String[] taps = {"Single", "Double", "Triple", "Long"};
    StringBuilder b = new StringBuilder("Last saved from this app (left / right)");
    for (int i = 0; i < 4; i++)
      b.append("\n").append(taps[i]).append(": ").append(prefs.getString("g" + i + 0, "not set"))
       .append(" / ").append(prefs.getString("g" + i + 1, "not set"));
    saved.setText(b);
  }
}
