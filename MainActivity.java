package app.bp1;

import android.Manifest;
import android.app.Activity;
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
  private LinearLayout root;
  private TextView status, battery, anc, log;
  private String left = "?", right = "?", box = "?";

  private final Runnable poll = new Runnable() {
    public void run() {
      if (socket != null) send("BA33", false);
      ui.postDelayed(this, 4000);
    }
  };

  @Override protected void onCreate(Bundle b) {
    super.onCreate(b);
    root = new LinearLayout(this);
    root.setOrientation(LinearLayout.VERTICAL);
    root.setPadding(40, 40, 40, 40);
    ScrollView scroll = new ScrollView(this);
    scroll.setFitsSystemWindows(true);
    scroll.addView(root);
    setContentView(scroll);

    status = text("Not connected");
    button(root, "Connect", this::connect);
    battery = text("Battery: waiting");

    title("Noise control");
    anc = text("");
    LinearLayout r = row();
    button(r, "Cancel", () -> send("BA3401FF", true));
    button(r, "Transparency", () -> send("BA3402FF", true));
    button(r, "Off", () -> send("BA3400FF", true));
    text("Cancelling strength");
    SeekBar strength = slider(100, 50);
    button(root, "Apply strength", () -> send("BA3401" + hex(strength.getProgress()), true));

    title("EQ presets");
    Spinner preset = spinner("0", "1", "2", "3", "4", "5", "6", "7");
    button(root, "Use preset", () -> send("BA31" + hex(preset.getSelectedItemPosition()), true));

    title("Custom EQ (experimental)");
    int[] freq = {100, 200, 400, 800, 1000, 3000, 6000, 10000};
    SeekBar[] bands = new SeekBar[8];
    for (int i = 0; i < 8; i++) {
      TextView label = text(freq[i] + " Hz: 0 dB");
      bands[i] = slider(24, 12);
      final int f = freq[i];
      bands[i].setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
        public void onProgressChanged(SeekBar s, int p, boolean u) { label.setText(f + " Hz: " + (p - 12) + " dB"); }
        public void onStartTrackingTouch(SeekBar s) {}
        public void onStopTrackingTouch(SeekBar s) {}
      });
    }
    button(root, "Upload custom EQ", () -> {
      StringBuilder s = new StringBuilder("BA3108");
      for (int i = 0; i < 8; i++)
        s.append(le(freq[i])).append(le((bands[i].getProgress() - 12) * 10 + 120)).append(le(10)).append("0100");
      send(s.toString(), true);
    });

    title("8D / spatial");
    r = row();
    button(r, "Off", () -> send("BA4300", true));
    button(r, "Music", () -> send("BA4301", true));
    button(r, "Cinema", () -> send("BA4302", true));

    title("Extras");
    toggle("In-ear detection", "BA26");
    toggle("Low-latency game mode", "BA24");

    title("Gestures");
    Spinner click = spinner("Single tap", "Double tap", "Triple tap", "Long press");
    Spinner side = spinner("Left", "Right", "Both");
    String[] names = {"None", "Play / pause", "Previous track", "Next track", "Voice assistant",
        "Game mode", "ANC toggle", "Spatial sound", "Volume up", "Volume down", "Bass boost"};
    int[] ids = {0, 1, 2, 3, 4, 5, 6, 7, 11, 12, 13};
    Spinner action = spinner(names);
    button(root, "Save gesture", () -> {
      String[] ops = {"01", "03", "00", "04"};
      String f = hex(ids[action.getSelectedItemPosition()]);
      int s = side.getSelectedItemPosition();
      send("BA22" + ops[click.getSelectedItemPosition()] + (s == 1 ? "FF" : f) + (s == 0 ? "FF" : f), true);
    });

    title("Log");
    log = text("");

    if (checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED)
      requestPermissions(new String[]{Manifest.permission.BLUETOOTH_CONNECT}, 1);
    ui.post(poll);
  }

  private void connect() {
    if (checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) {
      status.setText("Allow Nearby devices for this app in Settings");
      return;
    }
    status.setText("Connecting…");
    io.execute(() -> {
      close();
      BluetoothAdapter a = getSystemService(BluetoothManager.class).getAdapter();
      BluetoothDevice buds = null;
      for (BluetoothDevice d : a.getBondedDevices())
        if (d.getName() != null && d.getName().contains("BP1")) buds = d;
      if (buds == null) { show("Pair your BP1 Pro in Android Bluetooth settings first"); return; }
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
          show("Connected to " + buds.getName());
          BluetoothSocket live = s;
          new Thread(() -> read(live)).start();
          return;
        } catch (Exception e) {
          try { if (s != null) s.close(); } catch (IOException ignored) {}
        }
      }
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
      if (type == 0x02 && i + 4 < d.length) { left = v + "%"; right = (d[i + 4] & 255) + "%"; }
      else if (type == 0x27) box = v + "%";
      else if (type == 0x33 && v < 3) {
        anc.setText("Now: " + new String[]{"Off", "Noise cancelling", "Transparency"}[v]);
        continue;
      }
      StringBuilder h = new StringBuilder("Reply ");
      for (int j = i; j < d.length && (j == i || (d[j] & 255) != 0xAA); j++) h.append(hex(d[j] & 255));
      note(h.toString());
    }
    battery.setText("Battery: left " + left + ", right " + right + ", case " + box);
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
  private TextView text(String s) {
    TextView t = new TextView(this);
    t.setText(s);
    t.setTextSize(16);
    root.addView(t);
    return t;
  }
  private void title(String s) {
    TextView t = text(s);
    t.setTextSize(22);
    t.setPadding(0, 48, 0, 12);
  }
  private LinearLayout row() {
    LinearLayout r = new LinearLayout(this);
    root.addView(r);
    return r;
  }
  private void button(LinearLayout parent, String s, Runnable action) {
    Button b = new Button(this);
    b.setText(s);
    b.setOnClickListener((View v) -> action.run());
    parent.addView(b, new LinearLayout.LayoutParams(parent == root ? -1 : 0, -2, parent == root ? 0 : 1));
  }
  private SeekBar slider(int max, int start) {
    SeekBar s = new SeekBar(this);
    s.setMax(max);
    s.setProgress(start);
    s.setPadding(40, 24, 40, 24);
    root.addView(s);
    return s;
  }
  private Spinner spinner(String... items) {
    Spinner s = new Spinner(this);
    s.setAdapter(new ArrayAdapter<>(this, android.R.layout.simple_spinner_dropdown_item, items));
    root.addView(s);
    return s;
  }
  private void toggle(String name, String command) {
    text(name);
    LinearLayout r = row();
    button(r, "On", () -> send(command + "01", true));
    button(r, "Off", () -> send(command + "00", true));
  }
}
