package com.rox.controller.tv;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Intent;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.util.Log;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Keeps the phone control page running while other apps are on screen. A foreground service, so
 * Android doesn't kill the launcher process to free memory while you watch something.
 */
public class PhoneService extends Service {
    private static final String TAG = "PhoneService";

    private boolean initialized;
    private PhoneServer server;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService history = Executors.newSingleThreadExecutor();

    @Override
    public void onCreate() {
        super.onCreate();
        ensureStarted();
    }

    private void ensureStarted() {
        if (initialized) return;
        initialized = true;
        try {
            NotificationManager nm = getSystemService(NotificationManager.class);
            if (nm != null) {
                nm.createNotificationChannel(new NotificationChannel("phone", "Phone control", NotificationManager.IMPORTANCE_MIN));
            }
            Notification n = new Notification.Builder(this, "phone")
                    .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
                    .setContentTitle("Phone control is on")
                    .build();
            startForeground(1, n);
        } catch (Throwable t) {
            Log.w(TAG, "Foreground promotion skipped: " + t.getClass().getSimpleName());
        }
        try {
            RuntimeConfig.importFromStagingIfPresent(this);
            server = new PhoneServer(this);
            server.start();
            RuntimeConfig.addListener(configListener);
            updateHistoryPolling(RuntimeConfig.load(this).showRecentlyWatched);
        } catch (Throwable t) {
            Log.w(TAG, "PhoneServer start failed: " + t.getClass().getSimpleName());
        }
    }

    private final RuntimeConfig.Listener configListener = cfg -> {
        if (cfg != null) updateHistoryPolling(cfg.showRecentlyWatched);
    };

    private void updateHistoryPolling(boolean enabled) {
        main.removeCallbacks(pollHistory);
        if (enabled) main.postDelayed(pollHistory, PlayHistory.POLL_MS);
    }

    /** Notes what other apps are playing, for the "last played" row (see PlayHistory). */
    private final Runnable pollHistory = new Runnable() {
        @Override
        public void run() {
            PowerManager pm = getSystemService(PowerManager.class);
            if (pm != null && pm.isInteractive()) {
                history.execute(() -> PlayHistory.poll(PhoneService.this));
            }
            main.postDelayed(this, PlayHistory.POLL_MS);
        }
    };

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        ensureStarted();
        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        RuntimeConfig.removeListener(configListener);
        main.removeCallbacks(pollHistory);
        history.shutdownNow();
        if (server != null) {
            server.stop();
            server = null;
        }
        BrightnessEngine.get(this).onServiceDestroyed();
        initialized = false;
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
