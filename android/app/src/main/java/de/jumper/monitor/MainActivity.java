package de.jumper.monitor;

import android.Manifest;
import android.app.Activity;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothGatt;
import android.bluetooth.BluetoothGattCallback;
import android.bluetooth.BluetoothGattCharacteristic;
import android.bluetooth.BluetoothGattDescriptor;
import android.bluetooth.BluetoothGattService;
import android.bluetooth.BluetoothProfile;
import android.bluetooth.BluetoothSocket;
import android.bluetooth.le.ScanCallback;
import android.bluetooth.le.ScanResult;
import android.bluetooth.le.ScanSettings;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.location.LocationManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.provider.Settings;
import android.view.WindowManager;
import android.webkit.JavascriptInterface;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.GeolocationPermissions;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.InputStream;
import java.io.OutputStream;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Zeigt den Jumper Monitor und verbindet klassische Bluetooth-OBD-Stecker (SPP) wie Car Scanner. */
public class MainActivity extends Activity {
    static final String URL = "https://keimelruediger.github.io/jumper-monitor/";
    static final String HOST = "keimelruediger.github.io";
    static final UUID SPP = UUID.fromString("00001101-0000-1000-8000-00805F9B34FB");

    WebView wv;
    BluetoothAdapter ad;
    volatile BluetoothSocket sock;
    volatile OutputStream out;
    boolean rxReg = false;
    ValueCallback<Uri[]> pick;
    String saveText;

    final BroadcastReceiver rx = new BroadcastReceiver() {
        @Override public void onReceive(Context c, Intent i) {
            if (!BluetoothDevice.ACTION_FOUND.equals(i.getAction())) return;
            BluetoothDevice d = i.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE);
            if (d == null) return;
            try {
                JSONObject o = new JSONObject();
                o.put("type", "found");
                o.put("addr", d.getAddress());
                o.put("name", safeName(d));
                emit(o);
            } catch (Exception ignored) {}
        }
    };

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        wv = new WebView(this);
        setContentView(wv);
        WebSettings s = wv.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setDatabaseEnabled(true);
        s.setMediaPlaybackRequiresUserGesture(false);
        s.setCacheMode(WebSettings.LOAD_DEFAULT);
        wv.setWebChromeClient(new WebChromeClient() {
            @Override public void onGeolocationPermissionsShowPrompt(String origin, GeolocationPermissions.Callback cb) {
                boolean ok = HOST.equals(Uri.parse(origin).getHost())
                        && (Build.VERSION.SDK_INT < 23 || checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED);
                cb.invoke(origin, ok, false);
            }
            @Override public boolean onShowFileChooser(WebView v, ValueCallback<Uri[]> cb, FileChooserParams fp) {
                if (pick != null) pick.onReceiveValue(null);
                pick = cb;
                try {
                    startActivityForResult(new Intent(Intent.ACTION_GET_CONTENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*"), 2);
                } catch (Exception e) {
                    pick = null;
                    toast("Auf diesem Gerät fehlt eine Dateiauswahl.");
                    return false;
                }
                return true;
            }
        });
        wv.setWebViewClient(new WebViewClient() {
            @Override public boolean shouldOverrideUrlLoading(WebView v, WebResourceRequest r) {
                Uri u = r.getUrl();
                if (HOST.equals(u.getHost())) return false;
                try { startActivity(new Intent(Intent.ACTION_VIEW, u)); } catch (Exception ignored) {}
                return true;
            }
        });
        wv.addJavascriptInterface(new Bridge(), "JMNative");
        ad = BluetoothAdapter.getDefaultAdapter();
        askPermissions();
        try {
            registerReceiver(rx, new IntentFilter(BluetoothDevice.ACTION_FOUND));
            rxReg = true;
        } catch (Exception ignored) {}
        if (b != null) wv.restoreState(b); else wv.loadUrl(URL);
    }

    /** Victron-Funkdaten (Hersteller 0x02E1) mithören, ohne Verbindung zum Shunt. */
    final ScanCallback vic = new ScanCallback() {
        @Override public void onScanResult(int type, ScanResult r) {
            byte[] b = r.getScanRecord() == null ? null : r.getScanRecord().getManufacturerSpecificData(0x02E1);
            if (b == null || b.length < 16 || b[0] != 0x10 || (b[4] != 1 && b[4] != 2)) return;
            long now = System.currentTimeMillis();
            Long last = vicT.get(r.getDevice().getAddress());
            if (last != null && now - last < 900) return;
            vicT.put(r.getDevice().getAddress(), now);
            emitSimple("vic", "hex", hex(b));
        }
        @Override public void onScanFailed(int code) { emitSimple("blefail", "code", String.valueOf(code)); }
    };
    final Map<String, Long> vicT = new HashMap<>();

    static String hex(byte[] b) {
        StringBuilder h = new StringBuilder();
        for (byte x : b) h.append(String.format("%02x", x & 255));
        return h.toString();
    }

    boolean has(String p) { return Build.VERSION.SDK_INT < 23 || checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED; }
    boolean permBt() { return Build.VERSION.SDK_INT < 31 || (has(Manifest.permission.BLUETOOTH_SCAN) && has(Manifest.permission.BLUETOOTH_CONNECT)); }

    boolean locationOn() {
        if (Build.VERSION.SDK_INT < 23) return true;
        try {
            if (Build.VERSION.SDK_INT >= 28) return ((LocationManager) getSystemService(LOCATION_SERVICE)).isLocationEnabled();
            return Settings.Secure.getInt(getContentResolver(), Settings.Secure.LOCATION_MODE, 0) != 0;
        } catch (Exception e) { return true; }
    }

    /** null, wenn die LE-Suche Ergebnisse liefern kann, sonst der Grund. Android schweigt sonst einfach. */
    String bleBlock() {
        if (ad == null) return "Kein Bluetooth im Gerät.";
        if (!permBt()) return "Bluetooth-Berechtigung fehlt. Bitte in den Android-Einstellungen erlauben.";
        if (!has(Manifest.permission.ACCESS_FINE_LOCATION)) return "Standort-Berechtigung fehlt. Ohne sie zeigt Android keine Bluetooth-Geräte.";
        if (!ad.isEnabled()) return "Bluetooth ist ausgeschaltet.";
        if (!locationOn()) return "Der Standort ist ausgeschaltet. Bitte einschalten, sonst zeigt Android keine Bluetooth-Geräte.";
        if (ad.getBluetoothLeScanner() == null) return "Dieses Gerät stellt kein Bluetooth LE bereit.";
        return null;
    }

    void vicStop() {
        try { if (ad != null && ad.getBluetoothLeScanner() != null) ad.getBluetoothLeScanner().stopScan(vic); } catch (Exception ignored) {}
    }

    /** Akku-BMS über Bluetooth LE. Die Seite wählt Kanäle und Befehle, hier wird nur transportiert. */
    volatile BluetoothGatt gatt;
    final ScanCallback bmsScan = new ScanCallback() {
        @Override public void onScanResult(int type, ScanResult r) {
            try {
                String n = r.getScanRecord() == null ? null : r.getScanRecord().getDeviceName();
                JSONObject o = new JSONObject();
                o.put("type", "bmsdev");
                o.put("addr", r.getDevice().getAddress());
                o.put("name", n == null || n.isEmpty() ? safeName(r.getDevice()) : n);
                o.put("rssi", r.getRssi());
                byte[] v = r.getScanRecord() == null ? null : r.getScanRecord().getManufacturerSpecificData(0x02E1);
                if (v != null) o.put("vic", hex(v));
                emit(o);
            } catch (Exception ignored) {}
        }
        @Override public void onScanFailed(int code) { emitSimple("blefail", "code", String.valueOf(code)); }
    };

    void bmsScanStop() {
        try { if (ad != null && ad.getBluetoothLeScanner() != null) ad.getBluetoothLeScanner().stopScan(bmsScan); } catch (Exception ignored) {}
    }

    void gattClose() {
        BluetoothGatt g = gatt;
        gatt = null;
        if (g != null) try { g.disconnect(); g.close(); } catch (Exception ignored) {}
    }

    void gattData(BluetoothGatt g, byte[] b) {
        if (g != gatt || b == null) return;
        emitSimple("bmsdata", "hex", hex(b));
    }

    final BluetoothGattCallback gcb = new BluetoothGattCallback() {
        @Override public void onConnectionStateChange(BluetoothGatt g, int status, int state) {
            if (g != gatt) return;
            try {
                if (state == BluetoothProfile.STATE_CONNECTED) {
                    if (!g.requestMtu(247)) g.discoverServices();
                } else if (state == BluetoothProfile.STATE_DISCONNECTED) {
                    gattClose();
                    emitSimple("bmserr", "msg", "Der Akku hat die Verbindung beendet. Ist die LiThink-App geschlossen?");
                    emitSimple("bmsclosed", null, null);
                }
            } catch (SecurityException e) { gattClose(); emitSimple("bmserr", "msg", "Bluetooth-Berechtigung fehlt."); }
        }
        @Override public void onMtuChanged(BluetoothGatt g, int mtu, int status) {
            try { if (g == gatt) g.discoverServices(); } catch (SecurityException ignored) {}
        }
        @Override public void onServicesDiscovered(BluetoothGatt g, int status) {
            if (g != gatt) return;
            JSONArray a = new JSONArray();
            try {
                for (BluetoothGattService s : g.getServices()) for (BluetoothGattCharacteristic c : s.getCharacteristics()) {
                    int p = c.getProperties();
                    JSONObject o = new JSONObject();
                    o.put("s", s.getUuid().toString());
                    o.put("c", c.getUuid().toString());
                    o.put("n", (p & (BluetoothGattCharacteristic.PROPERTY_NOTIFY | BluetoothGattCharacteristic.PROPERTY_INDICATE)) != 0);
                    o.put("w", (p & (BluetoothGattCharacteristic.PROPERTY_WRITE | BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE)) != 0);
                    a.put(o);
                }
            } catch (Exception ignored) {}
            emitSimple("bmsopen", "chars", a.toString());
        }
        @Override public void onDescriptorWrite(BluetoothGatt g, BluetoothGattDescriptor d, int status) {
            if (g != gatt) return;
            if (status == BluetoothGatt.GATT_SUCCESS) emitSimple("bmssub", null, null);
            else emitSimple("bmserr", "msg", "Der Akku gibt keine Daten frei.");
        }
        @Override public void onCharacteristicChanged(BluetoothGatt g, BluetoothGattCharacteristic c) {
            if (Build.VERSION.SDK_INT < 33) gattData(g, c.getValue());
        }
        @Override public void onCharacteristicChanged(BluetoothGatt g, BluetoothGattCharacteristic c, byte[] v) { gattData(g, v); }
    };

    /** Bei mehreren Kanälen mit gleicher UUID den mit der passenden Eigenschaft nehmen. */
    BluetoothGattCharacteristic chr(BluetoothGatt g, String s, String c, int props) {
        for (BluetoothGattService x : g.getServices()) if (x.getUuid().toString().equals(s))
            for (BluetoothGattCharacteristic y : x.getCharacteristics())
                if (y.getUuid().toString().equals(c) && (y.getProperties() & props) != 0) return y;
        return null;
    }

    void toast(String t) { Toast.makeText(this, t, Toast.LENGTH_LONG).show(); }

    @Override protected void onActivityResult(int req, int res, Intent d) {
        super.onActivityResult(req, res, d);
        Uri u = res == RESULT_OK && d != null ? d.getData() : null;
        if (req == 2 && pick != null) {
            pick.onReceiveValue(u == null ? null : new Uri[]{u});
            pick = null;
        }
        if (req == 3) {
            if (u != null && saveText != null) {
                try (OutputStream o = getContentResolver().openOutputStream(u)) {
                    o.write(saveText.getBytes(StandardCharsets.UTF_8));
                    toast("Gespeichert.");
                } catch (Exception e) { toast("Speichern fehlgeschlagen."); }
            }
            saveText = null;
        }
    }

    void askPermissions() {
        if (Build.VERSION.SDK_INT < 23) return;
        List<String> need = new ArrayList<>();
        String[] want = Build.VERSION.SDK_INT >= 31
                ? new String[]{Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.ACCESS_FINE_LOCATION}
                : new String[]{Manifest.permission.ACCESS_FINE_LOCATION};
        for (String p : want) if (checkSelfPermission(p) != PackageManager.PERMISSION_GRANTED) need.add(p);
        if (!need.isEmpty()) requestPermissions(need.toArray(new String[0]), 1);
    }

    static String safeName(BluetoothDevice d) {
        try { String n = d.getName(); return n == null ? "" : n; } catch (SecurityException e) { return ""; }
    }

    void emit(JSONObject o) {
        final String js = "window.JMNativeEv&&window.JMNativeEv(" + o.toString() + ")";
        runOnUiThread(() -> { if (wv != null) wv.evaluateJavascript(js, null); });
    }

    void emitSimple(String type, String key, String val) {
        try {
            JSONObject o = new JSONObject();
            o.put("type", type);
            if (key != null) o.put(key, val);
            emit(o);
        } catch (Exception ignored) {}
    }

    synchronized void closeSock() {
        BluetoothSocket s = sock;
        sock = null;
        out = null;
        if (s != null) try { s.close(); } catch (Exception ignored) {}
    }

    BluetoothSocket open(BluetoothDevice dev) throws Exception {
        Exception last = null;
        for (int attempt = 0; attempt < 3; attempt++) {
            BluetoothSocket s = null;
            try {
                if (attempt == 0) s = dev.createRfcommSocketToServiceRecord(SPP);
                else if (attempt == 1) s = dev.createInsecureRfcommSocketToServiceRecord(SPP);
                else {
                    Method m = dev.getClass().getMethod("createRfcommSocket", int.class);
                    s = (BluetoothSocket) m.invoke(dev, 1);
                }
                s.connect();
                return s;
            } catch (Exception e) {
                last = e;
                if (s != null) try { s.close(); } catch (Exception ignored) {}
                try { Thread.sleep(400); } catch (InterruptedException ignored) {}
            }
        }
        throw last != null ? last : new Exception("Verbindung fehlgeschlagen");
    }

    class Bridge {
        @JavascriptInterface public String bonded() {
            JSONArray a = new JSONArray();
            try {
                if (ad != null) for (BluetoothDevice d : ad.getBondedDevices()) {
                    JSONObject o = new JSONObject();
                    o.put("addr", d.getAddress());
                    o.put("name", safeName(d));
                    a.put(o);
                }
            } catch (Exception ignored) {}
            return a.toString();
        }

        @JavascriptInterface public String startScan() {
            if (ad == null) return "kein Bluetooth im Gerät";
            try {
                if (!ad.isEnabled()) return "Bluetooth ist ausgeschaltet";
                if (ad.isDiscovering()) ad.cancelDiscovery();
                return ad.startDiscovery() ? "ok" : "Android lehnt die Suche ab, Standort einschalten";
            } catch (SecurityException e) {
                runOnUiThread(MainActivity.this::askPermissions);
                return "Berechtigung fehlt, bitte erlauben";
            }
        }

        @JavascriptInterface public void stopScan() {
            try { if (ad != null) ad.cancelDiscovery(); } catch (Exception ignored) {}
        }

        @JavascriptInterface public void connect(final String addr) {
            new Thread(() -> {
                closeSock();
                try {
                    if (ad == null) throw new Exception("Kein Bluetooth im Gerät.");
                    try { ad.cancelDiscovery(); } catch (Exception ignored) {}
                    BluetoothDevice dev = ad.getRemoteDevice(addr);
                    BluetoothSocket s = open(dev);
                    sock = s;
                    out = s.getOutputStream();
                    final InputStream in = s.getInputStream();
                    emitSimple("open", null, null);
                    new Thread(() -> {
                        byte[] buf = new byte[1024];
                        try {
                            int n;
                            while ((n = in.read(buf)) > 0) emitSimple("data", "text", new String(buf, 0, n, StandardCharsets.ISO_8859_1));
                        } catch (Exception ignored) {}
                        if (sock == s) { closeSock(); emitSimple("closed", null, null); }
                    }).start();
                } catch (SecurityException e) {
                    runOnUiThread(MainActivity.this::askPermissions);
                    emitSimple("error", "msg", "Bluetooth-Berechtigung fehlt. Bitte erlauben und erneut verbinden.");
                } catch (Exception e) {
                    emitSimple("error", "msg", "Verbindung zum Stecker fehlgeschlagen. Zündung an, Stecker fest drin, Car Scanner geschlossen?");
                }
            }).start();
        }

        @JavascriptInterface public void write(String s) {
            OutputStream o = out;
            if (o == null) return;
            try { o.write(s.getBytes(StandardCharsets.ISO_8859_1)); o.flush(); }
            catch (Exception e) { closeSock(); emitSimple("closed", null, null); }
        }

        @JavascriptInterface public void close() { closeSock(); }

        @JavascriptInterface public String startVictron() {
            if (ad == null) return "Kein Bluetooth im Gerät.";
            String no = bleBlock();
            if (no != null) return no;
            try {
                vicStop();
                /* ohne Filter: manche Radios filtern Herstellerdaten in der Hardware falsch */
                ad.getBluetoothLeScanner().startScan(null, new ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_BALANCED).build(), vic);
                return "ok";
            } catch (SecurityException e) {
                return "Bluetooth-Berechtigung fehlt. Bitte in den Android-Einstellungen erlauben.";
            } catch (Exception e) { return "Bluetooth-Empfang nicht möglich."; }
        }

        @JavascriptInterface public void stopVictron() { vicStop(); }

        @JavascriptInterface public String bleStatus() {
            JSONObject o = new JSONObject();
            try {
                o.put("app", getPackageManager().getPackageInfo(getPackageName(), 0).versionName);
                o.put("android", Build.VERSION.RELEASE);
                o.put("model", Build.MANUFACTURER + " " + Build.MODEL);
                o.put("on", ad != null && ad.isEnabled());
                o.put("le", ad != null && ad.getBluetoothLeScanner() != null && getPackageManager().hasSystemFeature(PackageManager.FEATURE_BLUETOOTH_LE));
                o.put("permBt", permBt());
                o.put("permLoc", has(Manifest.permission.ACCESS_FINE_LOCATION));
                o.put("loc", locationOn());
            } catch (Exception ignored) {}
            return o.toString();
        }

        @JavascriptInterface public void openSettings(final String what) {
            runOnUiThread(() -> {
                try {
                    startActivity("loc".equals(what) ? new Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS)
                            : new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + getPackageName())));
                } catch (Exception e) { toast("Bitte die Android-Einstellungen von Hand öffnen."); }
            });
        }

        @JavascriptInterface public String bmsScan() {
            if (ad == null) return "Kein Bluetooth im Gerät.";
            String no = bleBlock();
            if (no != null) { if (!permBt()) runOnUiThread(MainActivity.this::askPermissions); return no; }
            try {
                bmsScanStop();
                ad.getBluetoothLeScanner().startScan(null, new ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build(), bmsScan);
                return "ok";
            } catch (SecurityException e) {
                runOnUiThread(MainActivity.this::askPermissions);
                return "Berechtigung fehlt, bitte erlauben und noch einmal tippen.";
            } catch (Exception e) { return "Suche nicht möglich."; }
        }

        @JavascriptInterface public void bmsStopScan() { bmsScanStop(); }

        @JavascriptInterface public void bmsConnect(final String addr) {
            runOnUiThread(() -> {
                bmsScanStop();
                gattClose();
                try {
                    BluetoothDevice d = ad.getRemoteDevice(addr);
                    gatt = Build.VERSION.SDK_INT >= 23 ? d.connectGatt(MainActivity.this, false, gcb, BluetoothDevice.TRANSPORT_LE) : d.connectGatt(MainActivity.this, false, gcb);
                } catch (Exception e) { emitSimple("bmserr", "msg", "Verbindung zum Akku nicht möglich."); }
            });
        }

        @JavascriptInterface public void bmsSubscribe(final String s, final String c) {
            runOnUiThread(() -> {
                try {
                    BluetoothGatt g = gatt;
                    BluetoothGattCharacteristic x = chr(g, s, c, BluetoothGattCharacteristic.PROPERTY_NOTIFY | BluetoothGattCharacteristic.PROPERTY_INDICATE);
                    g.setCharacteristicNotification(x, true);
                    BluetoothGattDescriptor d = x.getDescriptor(UUID.fromString("00002902-0000-1000-8000-00805f9b34fb"));
                    if (d == null) { emitSimple("bmssub", null, null); return; }
                    d.setValue((x.getProperties() & BluetoothGattCharacteristic.PROPERTY_NOTIFY) != 0 ? BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE : BluetoothGattDescriptor.ENABLE_INDICATION_VALUE);
                    if (!g.writeDescriptor(d)) emitSimple("bmserr", "msg", "Der Akku gibt keine Daten frei.");
                } catch (Exception e) { emitSimple("bmserr", "msg", "Der Akku gibt keine Daten frei."); }
            });
        }

        @JavascriptInterface public void bmsWrite(final String s, final String c, final String hex) {
            runOnUiThread(() -> {
                try {
                    byte[] b = new byte[hex.length() / 2];
                    for (int i = 0; i < b.length; i++) b[i] = (byte) Integer.parseInt(hex.substring(2 * i, 2 * i + 2), 16);
                    BluetoothGatt g = gatt;
                    BluetoothGattCharacteristic x = chr(g, s, c, BluetoothGattCharacteristic.PROPERTY_WRITE | BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE);
                    x.setWriteType((x.getProperties() & BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE) != 0 ? BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE : BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT);
                    x.setValue(b);
                    g.writeCharacteristic(x);
                } catch (Exception ignored) {}
            });
        }

        @JavascriptInterface public void bmsClose() { runOnUiThread(MainActivity.this::gattClose); }

        @JavascriptInterface public void save(String name, String mime, String text) {
            runOnUiThread(() -> {
                saveText = text;
                try {
                    startActivityForResult(new Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
                            .setType(mime).putExtra(Intent.EXTRA_TITLE, name), 3);
                } catch (Exception e) { saveText = null; toast("Auf diesem Gerät fehlt eine Dateiauswahl."); }
            });
        }
    }

    @Override protected void onSaveInstanceState(Bundle b) { super.onSaveInstanceState(b); wv.saveState(b); }

    @Override public void onBackPressed() {
        if (wv != null && wv.canGoBack()) wv.goBack(); else moveTaskToBack(true);
    }

    @Override protected void onDestroy() {
        vicStop();
        bmsScanStop();
        gattClose();
        closeSock();
        if (rxReg) try { unregisterReceiver(rx); } catch (Exception ignored) {}
        if (wv != null) { wv.destroy(); wv = null; }
        super.onDestroy();
    }
}
