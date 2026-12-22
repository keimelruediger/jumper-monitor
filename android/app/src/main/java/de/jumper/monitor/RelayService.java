package de.jumper.monitor;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothServerSocket;
import android.bluetooth.BluetoothSocket;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.IBinder;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Handy-Seite: empfängt Bluetooth LE und reicht es über klassisches Bluetooth ans gekoppelte Radio weiter. */
public class RelayService extends Service {
    static final UUID ID = UUID.fromString("6d1c3a52-7f0b-4a7e-9c55-2b8e4f0a91d3");
    static volatile RelayService me;
    static volatile String err = "", peer = "";

    volatile boolean run = true;
    volatile BluetoothServerSocket srv;
    volatile BluetoothSocket sock;
    volatile OutputStream out;
    final ExecutorService tx = Executors.newSingleThreadExecutor();
    BluetoothAdapter ad;
    Le le;

    static String state() {
        try {
            RelayService m = me;
            return new JSONObject().put("on", m != null).put("up", m != null && m.out != null).put("name", peer).put("err", err).toString();
        } catch (Exception e) { return "{}"; }
    }

    @Override public IBinder onBind(Intent i) { return null; }

    @Override public void onCreate() {
        super.onCreate();
        err = "";
        peer = "";
        try {
            try { startForeground(1, note("Wartet auf das Radio")); }
            catch (Exception e) {
                if (Build.VERSION.SDK_INT < 29) throw e;
                startForeground(1, note("Wartet auf das Radio"), ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE);
            }
        } catch (Exception e) { err = "Android erlaubt den Dienst nicht. Bitte Bluetooth und Standort für die App erlauben."; run = false; stopSelf(); return; }
        me = this;
        ad = BluetoothAdapter.getDefaultAdapter();
        le = new Le(this, new Le.Sink() {
            @Override public void emit(JSONObject o) { send(o); }
            @Override public void askPerm() {}
        }, true);
        new Thread(this::serve).start();
    }

    @Override public int onStartCommand(Intent i, int f, int id) { return START_NOT_STICKY; }

    Notification note(String t) {
        Notification.Builder b;
        if (Build.VERSION.SDK_INT >= 26) {
            getSystemService(NotificationManager.class).createNotificationChannel(new NotificationChannel("relay", "Werte ans Radio", NotificationManager.IMPORTANCE_LOW));
            b = new Notification.Builder(this, "relay");
        } else b = new Notification.Builder(this);
        return b.setContentTitle("Jumper Monitor").setContentText(t).setSmallIcon(android.R.drawable.stat_sys_data_bluetooth).setOngoing(true)
                .setContentIntent(PendingIntent.getActivity(this, 0, new Intent(this, MainActivity.class), Build.VERSION.SDK_INT >= 23 ? PendingIntent.FLAG_IMMUTABLE : 0)).build();
    }

    void show(String t) { try { if (run) ((NotificationManager) getSystemService(NOTIFICATION_SERVICE)).notify(1, note(t)); } catch (Exception ignored) {} }

    void serve() {
        while (run) {
            BluetoothSocket s = null;
            try {
                if (srv == null) srv = ad.listenUsingRfcommWithServiceRecord("Jumper Monitor", ID);
                err = "";
                s = srv.accept();
                sock = s;
                out = s.getOutputStream();
                peer = MainActivity.safeName(s.getRemoteDevice());
                show("Sendet Werte an " + (peer.isEmpty() ? "das Radio" : peer));
                send(new JSONObject().put("type", "link").put("up", true).put("st", new JSONObject(le.bleStatus())));
                BufferedReader in = new BufferedReader(new InputStreamReader(s.getInputStream(), StandardCharsets.UTF_8));
                String l;
                while (run && (l = in.readLine()) != null) cmd(new JSONArray(l));
            } catch (Exception e) {
                if (s == null && run) {
                    err = ad != null && ad.isEnabled() ? "Bluetooth ist nicht bereit, neuer Versuch läuft." : "Bluetooth ist ausgeschaltet.";
                    closeSrv();
                    try { Thread.sleep(4000); } catch (InterruptedException ignored) {}
                }
            }
            if (s != null) {
                out = null;
                sock = null;
                try { s.close(); } catch (Exception ignored) {}
                le.stopAll();
                show("Wartet auf das Radio");
            }
        }
    }

    void cmd(JSONArray a) {
        String r = "ok";
        switch (a.optString(0)) {
            case "vic": r = le.startVictron(); break;
            case "vicstop": le.stopVictron(); break;
            case "scan": r = le.bmsScan(); break;
            case "scanstop": le.bmsStopScan(); break;
            case "conn": le.bmsConnect(a.optString(1)); break;
            case "sub": le.bmsSubscribe(a.optString(1), a.optString(2)); break;
            case "wr": le.bmsWrite(a.optString(1), a.optString(2), a.optString(3)); break;
            case "close": le.bmsClose(); break;
        }
        if (!"ok".equals(r)) le.emitSimple("remerr", "msg", "Handy: " + r);
    }

    void send(JSONObject o) {
        final OutputStream t = out;
        if (t == null) return;
        final byte[] b = (o.toString() + "\n").getBytes(StandardCharsets.UTF_8);
        try {
            tx.execute(() -> { try { t.write(b); t.flush(); } catch (Exception e) { BluetoothSocket s = sock; if (s != null) try { s.close(); } catch (Exception ignored) {} } });
        } catch (Exception ignored) {}
    }

    void closeSrv() { BluetoothServerSocket x = srv; srv = null; if (x != null) try { x.close(); } catch (Exception ignored) {} }

    @Override public void onDestroy() {
        run = false;
        if (me == this) me = null;
        closeSrv();
        BluetoothSocket s = sock;
        if (s != null) try { s.close(); } catch (Exception ignored) {}
        if (le != null) le.stopAll();
        tx.shutdown();
        super.onDestroy();
    }
}
