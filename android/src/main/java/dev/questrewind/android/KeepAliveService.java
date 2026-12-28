package dev.questrewind.android;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Intent;
import android.os.IBinder;
import android.os.PowerManager;

import dev.questrewind.core.Json;

/** Keeps downloads running while another app is open, and stops by itself when there is nothing left to do. */
public class KeepAliveService extends Service {
    private PowerManager.WakeLock lock;
    private Thread watcher;

    @Override public IBinder onBind(Intent i) { return null; }

    @Override public int onStartCommand(Intent i, int flags, int id) {
        NotificationManager m = getSystemService(NotificationManager.class);
        m.createNotificationChannel(new NotificationChannel("work", "Downloads", NotificationManager.IMPORTANCE_LOW));
        startForeground(1, new Notification.Builder(this, "work").setSmallIcon(R.drawable.icon).setContentTitle("Quest Rewind is running").build());
        if (watcher == null) {
            lock = getSystemService(PowerManager.class).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "rewind:work");
            watcher = new Thread(this::watch, "keep-alive");
            watcher.start();
        }
        return START_NOT_STICKY;
    }

    private void watch() {
        try {
            for (int idle = 0; idle < 6 || MainActivity.current != null; idle++) {
                if (busy()) { idle = 0; lock.acquire(60000); }
                Thread.sleep(10000);
            }
        } catch (InterruptedException e) { return; }
        stopSelf();
    }

    private boolean busy() {
        RewindApp app = (RewindApp) getApplication();
        if (app.core == null) return false;
        for (Object d : app.core.downloads.list()) if (active(d)) return true;
        for (Object j : app.core.jobs.list()) if (active(j)) return true;
        return false;
    }

    private static boolean active(Object o) { String s = Json.str(o, "status"); return s.equals("running") || s.equals("queued"); }

    @Override public void onDestroy() {
        if (watcher != null) watcher.interrupt();
        if (lock != null && lock.isHeld()) lock.release();
        super.onDestroy();
    }
}
