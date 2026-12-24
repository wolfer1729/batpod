package com.batpod.app;

import android.Manifest;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.IBinder;
import android.os.PowerManager;

/**
 * Keeps Batpod running while it is connected, also with the screen off or another app open:
 * a foreground service with a notification, plus a partial wake lock so the keepalive timers run.
 */
public class BatpodService extends Service {

    private static final String CHANNEL = "link";
    private PowerManager.WakeLock wakeLock;

    static void start(Context c) {
        Intent i = new Intent(c, BatpodService.class);
        try {
            c.startForegroundService(i);
        } catch (Exception e) {
            Core.get(c).log("Could not keep Batpod running in the background: " + e.getMessage());
        }
    }

    static void stop(Context c) {
        c.stopService(new Intent(c, BatpodService.class));
    }

    @Override
    public void onCreate() {
        super.onCreate();
        NotificationManager nm = getSystemService(NotificationManager.class);
        nm.createNotificationChannel(new NotificationChannel(CHANNEL, "Tripper connection", NotificationManager.IMPORTANCE_LOW));

        PendingIntent open = PendingIntent.getActivity(this, 0, new Intent(this, MainActivity.class),
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        Notification n = new Notification.Builder(this, CHANNEL)
                .setSmallIcon(R.drawable.ic_stat_bat)
                .setContentTitle("Batpod")
                .setContentText("Connected to your Tripper. Open Batpod to stop.")
                .setContentIntent(open)
                .setOngoing(true)
                .build();

        try {
            if (Build.VERSION.SDK_INT >= 29) {
                int type = ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE;
                if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED) {
                    type |= ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION;
                }
                startForeground(1, n, type);
            } else {
                startForeground(1, n);
            }
        } catch (Exception e) {
            Core.get(this).log("Could not keep Batpod running in the background: " + e.getMessage());
        }

        PowerManager pm = getSystemService(PowerManager.class);
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Batpod:link");
        wakeLock.acquire(6 * 60 * 60 * 1000L); // at most 6 h, released on stop
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        return START_NOT_STICKY;
    }

    @Override
    public void onDestroy() {
        if (wakeLock != null && wakeLock.isHeld()) wakeLock.release();
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
