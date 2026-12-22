package de.jumper.monitor;

import android.Manifest;
import android.app.Activity;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothSocket;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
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
import java.util.List;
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
        closeSock();
        if (rxReg) try { unregisterReceiver(rx); } catch (Exception ignored) {}
        if (wv != null) { wv.destroy(); wv = null; }
        super.onDestroy();
    }
}
