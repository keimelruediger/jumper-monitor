package de.jumper.monitor;

import android.Manifest;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.os.Build;

/** Handy-Seite: startet den Dienst von selbst nach Neustart, App-Update oder wenn sich Bluetooth verbindet. */
public class AutoStart extends BroadcastReceiver {
    static void want(Context c, boolean on) { c.getSharedPreferences("jm", 0).edit().putBoolean("relay", on).apply(); }
    static boolean wanted(Context c) { return c.getSharedPreferences("jm", 0).getBoolean("relay", false); }

    static boolean has(Context c, String p) { return c.checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED; }

    /** Aus dem Hintergrund empfängt Android Bluetooth LE nur mit Standort "Immer zulassen". */
    static boolean allowed(Context c) {
        if (Build.VERSION.SDK_INT < 23) return true;
        if (!has(c, Manifest.permission.ACCESS_FINE_LOCATION)) return false;
        if (Build.VERSION.SDK_INT >= 31 && !(has(c, Manifest.permission.BLUETOOTH_SCAN) && has(c, Manifest.permission.BLUETOOTH_CONNECT))) return false;
        return Build.VERSION.SDK_INT < 29 || has(c, Manifest.permission.ACCESS_BACKGROUND_LOCATION);
    }

    @Override public void onReceive(Context c, Intent i) {
        String a = i == null ? null : i.getAction();
        if (!Intent.ACTION_BOOT_COMPLETED.equals(a) && !Intent.ACTION_MY_PACKAGE_REPLACED.equals(a)
                && !"android.bluetooth.device.action.ACL_CONNECTED".equals(a)) return;
        if (RelayService.me != null || !wanted(c) || !allowed(c)) return;
        try {
            Intent s = new Intent(c, RelayService.class);
            if (Build.VERSION.SDK_INT >= 26) c.startForegroundService(s); else c.startService(s);
        } catch (Exception ignored) {}
    }
}
