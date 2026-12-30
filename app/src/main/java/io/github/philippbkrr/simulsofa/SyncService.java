package io.github.philippbkrr.simulsofa;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.IBinder;
import android.util.Log;

/**
 * Vordergrund-Dienst, solange der Online-Sync aktiv ist. Ohne ihn friert Android (ab 13/14, "cached app freezer")
 * die App ein, sobald die Streaming-App im Vordergrund ist; im Emulator (Android 14) nach etwa 10 s gemessen.
 */
public class SyncService extends Service {
    static void start(Context c) {
        try {
            Intent i = new Intent(c, SyncService.class);
            if (Build.VERSION.SDK_INT >= 26) c.startForegroundService(i); else c.startService(i);
        } catch (Exception e) {
            Log.w(Probe.TAG, "Vordergrund-Dienst nicht startbar: " + e);
        }
    }

    static void stop(Context c) {
        try { c.stopService(new Intent(c, SyncService.class)); } catch (Exception ignored) { }
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        NotificationManager nm = getSystemService(NotificationManager.class);
        nm.createNotificationChannel(new NotificationChannel("sync", "SimulSofa Sync", NotificationManager.IMPORTANCE_LOW));
        Notification n = new Notification.Builder(this, "sync")
                .setContentTitle("SimulSofa synchronisiert")
                .setContentText("Gemeinsames Schauen ist aktiv")
                .setSmallIcon(android.R.drawable.ic_media_play)
                .setOngoing(true)
                .build();
        try {
            if (Build.VERSION.SDK_INT >= 34) startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
            else startForeground(1, n);
        } catch (Exception e) {
            Log.w(Probe.TAG, "startForeground fehlgeschlagen: " + e);
        }
        Probe.get(this);
        return START_STICKY;
    }

    @Override public IBinder onBind(Intent intent) { return null; }
}
