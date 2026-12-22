package de.jumper.monitor;

import android.Manifest;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothGatt;
import android.bluetooth.BluetoothGattCallback;
import android.bluetooth.BluetoothGattCharacteristic;
import android.bluetooth.BluetoothGattDescriptor;
import android.bluetooth.BluetoothGattService;
import android.bluetooth.BluetoothProfile;
import android.bluetooth.le.ScanCallback;
import android.bluetooth.le.ScanFilter;
import android.bluetooth.le.ScanResult;
import android.bluetooth.le.ScanSettings;
import android.content.Context;
import android.content.pm.PackageManager;
import android.location.LocationManager;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.json.JSONArray;
import org.json.JSONObject;

/** Alles rund um Bluetooth LE: Victron mithören und Akku-BMS auslesen. Läuft in der App und im Handy-Dienst. */
class Le {
    interface Sink { void emit(JSONObject o); void askPerm(); }

    final Context ctx;
    final Sink sink;
    final boolean bg;
    final BluetoothAdapter ad = BluetoothAdapter.getDefaultAdapter();
    final Handler ui = new Handler(Looper.getMainLooper());

    Le(Context c, Sink s, boolean background) { ctx = c; sink = s; bg = background; }

    void emit(JSONObject o) { sink.emit(o); }

    void emitSimple(String type, String key, String val) {
        try {
            JSONObject o = new JSONObject();
            o.put("type", type);
            if (key != null) o.put(key, val);
            emit(o);
        } catch (Exception ignored) {}
    }

    void stopAll() { vicStop(); bmsScanStop(); gattClose(); }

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

    boolean has(String p) { return Build.VERSION.SDK_INT < 23 || ctx.checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED; }
    boolean permBt() { return Build.VERSION.SDK_INT < 31 || (has(Manifest.permission.BLUETOOTH_SCAN) && has(Manifest.permission.BLUETOOTH_CONNECT)); }

    boolean locationOn() {
        if (Build.VERSION.SDK_INT < 23) return true;
        try {
            if (Build.VERSION.SDK_INT >= 28) return ((LocationManager) ctx.getSystemService(Context.LOCATION_SERVICE)).isLocationEnabled();
            return Settings.Secure.getInt(ctx.getContentResolver(), Settings.Secure.LOCATION_MODE, 0) != 0;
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
                o.put("name", n == null || n.isEmpty() ? MainActivity.safeName(r.getDevice()) : n);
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

    String startVictron() {
        if (ad == null) return "Kein Bluetooth im Gerät.";
        String no = bleBlock();
        if (no != null) return no;
        try {
            vicStop();
            /* Im Vordergrund ohne Filter, manche Radios filtern falsch. Im Hintergrund verlangt Android einen Filter. */
            List<ScanFilter> f = !bg ? null : Collections.singletonList(new ScanFilter.Builder().setManufacturerData(0x02E1, new byte[]{0x10}, new byte[]{(byte) 0xFF}).build());
            ad.getBluetoothLeScanner().startScan(f, new ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_BALANCED).build(), vic);
            return "ok";
        } catch (SecurityException e) {
            return "Bluetooth-Berechtigung fehlt. Bitte in den Android-Einstellungen erlauben.";
        } catch (Exception e) { return "Bluetooth-Empfang nicht möglich."; }
    }

    void stopVictron() { vicStop(); }

    String bleStatus() {
        JSONObject o = new JSONObject();
        try {
            o.put("app", ctx.getPackageManager().getPackageInfo(ctx.getPackageName(), 0).versionName);
            o.put("android", Build.VERSION.RELEASE);
            o.put("model", Build.MANUFACTURER + " " + Build.MODEL);
            o.put("on", ad != null && ad.isEnabled());
            o.put("le", ad != null && ad.getBluetoothLeScanner() != null && ctx.getPackageManager().hasSystemFeature(PackageManager.FEATURE_BLUETOOTH_LE));
            o.put("permBt", permBt());
            o.put("permLoc", has(Manifest.permission.ACCESS_FINE_LOCATION));
            o.put("loc", locationOn());
        } catch (Exception ignored) {}
        return o.toString();
    }

    String bmsScan() {
        if (ad == null) return "Kein Bluetooth im Gerät.";
        String no = bleBlock();
        if (no != null) { if (!permBt()) sink.askPerm(); return no; }
        try {
            bmsScanStop();
            ad.getBluetoothLeScanner().startScan(null, new ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build(), bmsScan);
            return "ok";
        } catch (SecurityException e) {
            sink.askPerm();
            return "Berechtigung fehlt, bitte erlauben und noch einmal tippen.";
        } catch (Exception e) { return "Suche nicht möglich."; }
    }

    void bmsStopScan() { bmsScanStop(); }

    void bmsConnect(final String addr) {
        ui.post(() -> {
            bmsScanStop();
            gattClose();
            try {
                BluetoothDevice d = ad.getRemoteDevice(addr);
                gatt = Build.VERSION.SDK_INT >= 23 ? d.connectGatt(ctx, false, gcb, BluetoothDevice.TRANSPORT_LE) : d.connectGatt(ctx, false, gcb);
            } catch (Exception e) { emitSimple("bmserr", "msg", "Verbindung zum Akku nicht möglich."); }
        });
    }

    void bmsSubscribe(final String s, final String c) {
        ui.post(() -> {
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

    /** Nur die vier Lesebefehle der App. Alles andere würde den Akku verstellen können. */
    static boolean readOnly(String hex) { return hex != null && hex.matches("dda50300fffd77|dda50400fffc77|aa5590eb9[67]0{28}[0-9a-f]{2}"); }

    void bmsWrite(final String s, final String c, final String hex) {
        if (!readOnly(hex)) return;
        ui.post(() -> {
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

    void bmsClose() { ui.post(this::gattClose); }
}
