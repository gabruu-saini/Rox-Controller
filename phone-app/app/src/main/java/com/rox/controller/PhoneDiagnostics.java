package com.rox.controller;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.res.ColorStateList;
import android.graphics.Bitmap;
import android.graphics.Typeface;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.widget.CheckBox;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.util.concurrent.ExecutorService;
import java.util.function.BooleanSupplier;

/** Activity-scoped lifecycle and consent UI, shared by Advanced and shake. */
final class PhoneDiagnostics implements SensorEventListener {
    private final Activity activity;
    private final SharedPreferences prefs;
    private final TvApi api;
    private final ExecutorService worker;
    private final BooleanSupplier sensitive;
    private final BooleanSupplier micActive;
    private final SensorManager sensors;
    private final Sensor accelerometer;
    private final ShakeDetector detector = new ShakeDetector();
    final DiagnosticLog log = new DiagnosticLog();
    private boolean resumed, registered, capturing;
    private AlertDialog current;

    PhoneDiagnostics(Activity activity, SharedPreferences prefs, TvApi api, ExecutorService worker,
                     BooleanSupplier sensitive, BooleanSupplier micActive) {
        this.activity = activity;
        this.prefs = prefs;
        this.api = api;
        this.worker = worker;
        this.sensitive = sensitive;
        this.micActive = micActive;
        sensors = activity.getSystemService(SensorManager.class);
        accelerometer = sensors == null ? null : sensors.getDefaultSensor(Sensor.TYPE_ACCELEROMETER);
        worker.execute(() -> ReportFiles.prune(activity.getCacheDir()));
        log.event("App opened");
    }

    boolean shakeAvailable() { return accelerometer != null; }

    boolean shakeEnabled() {
        return ShakeDetector.enabled(prefs::getBoolean);
    }

    void setShakeEnabled(boolean enabled) {
        prefs.edit().putBoolean(ShakeDetector.PREFERENCE, enabled).apply();
        if (!enabled) unregister();
        else if (!registered) message("Shake detection starts when you next return to Rox");
    }

    void onResume() {
        resumed = true;
        if (shakeAvailable() && shakeEnabled()) {
            registered = sensors.registerListener(this, accelerometer, SensorManager.SENSOR_DELAY_UI);
            if (!registered) log.event("Accelerometer unavailable");
        }
    }

    private void unregister() {
        registered = false;
        if (sensors != null) sensors.unregisterListener(this);
        detector.reset();
    }

    void onPause() {
        resumed = false;
        unregister();
    }

    void onDestroy() {
        onPause();
        if (current != null) current.dismiss();
    }

    @Override public void onAccuracyChanged(Sensor sensor, int accuracy) {}

    @Override public void onSensorChanged(SensorEvent event) {
        // Focus also excludes setup, QR, key entry and other modal windows.
        if (!registered || !ready() || !activity.hasWindowFocus() || sensitive.getAsBoolean()
                || micActive.getAsBoolean()) {
            detector.reset();
            return;
        }
        float[] v = event.values;
        if (detector.sample(event.timestamp / 1_000_000L, v[0], v[1], v[2])) reportBug();
    }

    private boolean foreground() {
        return resumed && !activity.isFinishing() && !activity.isDestroyed();
    }

    private boolean ready() { return foreground() && current == null && !capturing; }

    private void message(String text) {
        Toast.makeText(activity, text, Toast.LENGTH_SHORT).show();
    }

    private void show(AlertDialog dialog) {
        current = dialog;
        dialog.setOnDismissListener(ignored -> {
            if (current == dialog) current = null;
            if (!worker.isShutdown()) worker.execute(() -> ReportFiles.prune(activity.getCacheDir()));
        });
        dialog.show();
    }

    private AlertDialog progress(String text) {
        AlertDialog dialog = RoxTheme.alert(activity).setMessage(text)
                .setNegativeButton("Cancel", null).create();
        show(dialog);
        return dialog;
    }

    private boolean finishProgress(AlertDialog dialog) {
        if (current != dialog || !dialog.isShowing()) return false;
        dialog.dismiss();
        return foreground();
    }

    void exportConfig() {
        if (!ready()) return;
        AlertDialog loading = progress("Reading TV settings for preview…");
        worker.execute(() -> {
            try {
                String json = TvConfigExport.collect(activity.getApplicationContext(), api);
                activity.runOnUiThread(() -> {
                    if (!finishProgress(loading)) return;
                    log.event("TV config preview prepared");
                    show(preview(activity, "Export TV Config", "Redacted JSON · null means unavailable", json, null)
                            .setNeutralButton("Copy", (d, w) -> DiagnosticShare.copy(activity, "TV Config", json))
                            .setPositiveButton("Share redacted JSON", (d, w) -> DiagnosticShare.choose(activity,
                                    new Intent(Intent.ACTION_SEND).setType("text/plain")
                                            .putExtra(Intent.EXTRA_TEXT, json), "Share redacted JSON"))
                            .create());
                });
            } catch (Exception e) {
                log.event("TV config preview failed");
                activity.runOnUiThread(() -> {
                    if (finishProgress(loading)) message("Could not prepare TV config");
                });
            }
        });
    }

    void reportBug() {
        if (!ready()) return;
        capturing = true;
        ReportScreenshot.capture(activity, () -> foreground() && !sensitive.getAsBoolean(), image -> {
            capturing = false;
            if (!ready()) return;
            String text = log.report();
            LinearLayout attachments = new LinearLayout(activity);
            attachments.setOrientation(LinearLayout.VERTICAL);
            UiKit.Colors colors = new UiKit.Colors(activity);
            CheckBox include = new CheckBox(activity);
            include.setMinHeight(dp(activity, 48));
            include.setButtonTintList(ColorStateList.valueOf(colors.primary));
            include.setTextColor(image == null ? colors.onSurfaceMuted : colors.onSurface);
            include.setChecked(false);
            include.setEnabled(image != null);
            include.setText(image == null ? "Screenshot unavailable" : "Include Screenshot (PNG)");
            attachments.addView(include);
            if (image != null) {
                ImageView thumbnail = new ImageView(activity);
                thumbnail.setImageBitmap(image);
                thumbnail.setAdjustViewBounds(true);
                thumbnail.setMaxHeight(dp(activity, 220));
                thumbnail.setContentDescription("Review screenshot for personal information");
                attachments.addView(thumbnail);
            }
            show(preview(activity, "Report a Bug",
                    "Attached: versions and redacted events (TXT). Check the optional screenshot for private details.",
                    text, attachments)
                    .setPositiveButton("Share report", (d, w) -> shareReport(text, include.isChecked() ? image : null))
                    .create());
        });
    }

    private void shareReport(String text, Bitmap image) {
        AlertDialog saving = progress("Preparing attachments…");
        worker.execute(() -> {
            try {
                Intent send = DiagnosticShare.report(activity.getCacheDir(), text, image);
                activity.runOnUiThread(() -> {
                    if (finishProgress(saving)) DiagnosticShare.choose(activity, send, "Share bug report");
                });
            } catch (Exception e) {
                log.event("Report preparation failed");
                activity.runOnUiThread(() -> {
                    if (finishProgress(saving)) message("Could not prepare the report");
                });
            }
        });
    }

    static AlertDialog.Builder preview(Activity activity, String title, String note, String content,
                                       LinearLayout attachments) {
        UiKit.Colors colors = new UiKit.Colors(activity);
        ScrollView scroll = new ScrollView(activity);
        LinearLayout body = new LinearLayout(activity);
        body.setOrientation(LinearLayout.VERTICAL);
        int pad = dp(activity, 20);
        body.setPadding(pad, pad / 2, pad, pad / 2);
        TextView explanation = new TextView(activity);
        explanation.setText(note);
        explanation.setTextColor(colors.onSurfaceVariant);
        explanation.setPadding(0, 0, 0, pad / 2);
        body.addView(explanation);
        if (attachments != null) body.addView(attachments);
        TextView text = new TextView(activity);
        text.setText(content);
        text.setTypeface(Typeface.MONOSPACE);
        text.setTextSize(13);
        text.setTextColor(colors.onSurface);
        text.setBackground(UiKit.shape(activity, colors.surfaceContainer, 16));
        text.setPadding(pad / 2, pad / 2, pad / 2, pad / 2);
        body.addView(text);
        scroll.addView(body);
        return RoxTheme.alert(activity)
                .setTitle(title).setView(scroll).setNegativeButton("Cancel", null);
    }

    private static int dp(Activity activity, int value) {
        return Math.round(value * activity.getResources().getDisplayMetrics().density);
    }
}
