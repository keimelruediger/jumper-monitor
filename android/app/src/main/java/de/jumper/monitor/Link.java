package de.jumper.monitor;

import android.bluetooth.BluetoothSocket;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Radio-Seite: hält über klassisches Bluetooth die Leitung zum Handy, das Bluetooth LE für uns empfängt. */
class Link {
    /** Nur diese Meldungen darf das Handy in die Seite geben. */
    static final Set<String> OK = new HashSet<>(Arrays.asList("vic", "bmsdev", "blefail", "bmsopen", "bmssub", "bmsdata", "bmserr", "bmsclosed", "link", "remerr"));

    final MainActivity a;
    final String addr;
    final ExecutorService tx = Executors.newSingleThreadExecutor();
    volatile boolean run = true;
    volatile BluetoothSocket sock;
    volatile OutputStream out;
    volatile JSONObject hello;

    Link(MainActivity act, String address, final long delay) {
        a = act;
        addr = address;
        new Thread(() -> loop(delay)).start();
    }

    void loop(long wait) {
        while (run) {
            try { Thread.sleep(wait); } catch (InterruptedException ignored) {}
            wait = 20000;
            if (!run) return;
            /* Der OBD-Stecker geht vor, sein Verbindungsaufbau soll nicht gestört werden. */
            if (a.obdBusy) { wait = 2000; continue; }
            BluetoothSocket s = null;
            boolean was = false;
            String why = "Das Handy antwortet nicht.";
            try {
                if (!a.ad.isEnabled()) throw new Exception("Bluetooth ist ausgeschaltet.");
                s = a.ad.getRemoteDevice(addr).createRfcommSocketToServiceRecord(RelayService.ID);
                sock = s;
                s.connect();
                out = s.getOutputStream();
                BufferedReader in = new BufferedReader(new InputStreamReader(s.getInputStream(), StandardCharsets.UTF_8));
                String l;
                while (run && (l = in.readLine()) != null) {
                    JSONObject o = new JSONObject(l);
                    String t = o.optString("type");
                    if (!OK.contains(t)) continue;
                    if ("link".equals(t)) { hello = o; was = true; }
                    if (run) a.emit(o);
                }
            } catch (SecurityException e) { why = "Bluetooth-Berechtigung fehlt.";
            } catch (Exception ignored) {}
            out = null;
            hello = null;
            sock = null;
            if (s != null) try { s.close(); } catch (Exception ignored) {}
            if (!run) return;
            if (was) wait = 5000;
            try {
                a.emit(new JSONObject().put("type", "link").put("up", false).put("msg", was ? "Verbindung zum Handy unterbrochen." : why));
            } catch (Exception ignored) {}
        }
    }

    void hello() { JSONObject h = hello; if (h != null) a.emit(h); }

    void send(String... p) {
        final OutputStream o = out;
        if (o == null || hello == null) return;
        final byte[] b = (new JSONArray(Arrays.asList(p)).toString() + "\n").getBytes(StandardCharsets.UTF_8);
        try {
            tx.execute(() -> { try { o.write(b); o.flush(); } catch (Exception e) { BluetoothSocket s = sock; if (s != null) try { s.close(); } catch (Exception ignored) {} } });
        } catch (Exception ignored) {}
    }

    String ask(String cmd) {
        if (hello == null) return "Das Handy ist noch nicht verbunden.";
        send(cmd);
        return "ok";
    }

    String status() {
        try {
            JSONObject h = hello, o = h == null ? new JSONObject() : new JSONObject(h.getJSONObject("st").toString());
            return o.put("link", true).put("up", h != null).toString();
        } catch (Exception e) { return "{\"link\":true,\"up\":false}"; }
    }

    void stop() {
        run = false;
        BluetoothSocket s = sock;
        if (s != null) try { s.close(); } catch (Exception ignored) {}
        tx.shutdown();
    }
}
