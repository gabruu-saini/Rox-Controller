package com.rox.controller.tv;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.res.ColorStateList;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.text.format.Formatter;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.lang.ref.WeakReference;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static com.rox.controller.tv.LocalSendProtocol.*;

/** Non-exported, visibly foreground receive window. A paused receiver is a closed receiver. */
public final class LocalSendActivity extends Activity implements LocalSendReceiver.Listener {
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static WeakReference<TvTheme> launcherTheme;
    private static LocalSendActivity visible; // main thread only
    private final CountDownLatch ready = new CountDownLatch(1);
    private volatile boolean listening;
    private LocalSendReceiver receiver;
    private TvTheme theme;
    private TextView title, detail, note;
    private LinearLayout actions;
    private ProgressBar progress;
    private boolean ended;

    static void open(Context context) {
        if (context instanceof HomeActivity home) launcherTheme = new WeakReference<>(home.theme);
        Intent intent = new Intent(context, LocalSendActivity.class).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP);
        if (!(context instanceof Activity)) intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        context.startActivity(intent);
    }

    /** Called from the paired PhoneServer worker. Don't report success for a blocked activity launch. */
    static boolean control(Context context, boolean start) throws InterruptedException {
        CountDownLatch dispatched = new CountDownLatch(1);
        LocalSendActivity[] target = new LocalSendActivity[1];
        MAIN.post(() -> {
            if (!start) {
                if (visible != null) visible.finish();
                dispatched.countDown();
                return;
            }
            if (visible != null && visible.ended) visible.finish();
            if (visible == null) {
                try { open(context); }
                catch (RuntimeException blocked) { dispatched.countDown(); return; }
            }
            Runnable check = new Runnable() {
                int attempts = 30;
                @Override public void run() {
                    if (visible == null && --attempts > 0) { MAIN.postDelayed(this, 100); return; }
                    target[0] = visible;
                    dispatched.countDown();
                }
            };
            check.run();
        });
        if (!dispatched.await(4, TimeUnit.SECONDS)) return false;
        if (!start) return true;
        return target[0] != null && target[0].ready.await(2, TimeUnit.SECONDS) && target[0].listening;
    }

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        // Never reopen a listener when Android restores an old activity after process death.
        if (state != null) { finish(); return; }
        theme = launcherTheme == null ? null : launcherTheme.get();
        launcherTheme = null;
        if (theme == null) theme = TvTheme.of(this);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        getWindow().getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_FULLSCREEN
                | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY);
        FrameLayout dim = new FrameLayout(this);
        dim.setBackgroundColor(0x99040B16);
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(dp(28), dp(28), dp(28), dp(28));
        card.setBackground(theme.panel(this, 24));
        int width = Math.min(dp(472), getResources().getDisplayMetrics().widthPixels - dp(64));
        dim.addView(card, new FrameLayout.LayoutParams(width, -2, Gravity.CENTER));

        LinearLayout brand = new LinearLayout(this);
        brand.setGravity(Gravity.CENTER_VERTICAL);
        ImageView icon = new ImageView(this);
        icon.setImageResource(R.drawable.ic_receive);
        icon.setColorFilter(theme.accent);
        brand.addView(icon, dp(24), dp(24));
        TextView label = Ui.text(this, 500, 16, theme.accent);
        label.setText("LocalSend");
        label.setPadding(dp(8), 0, 0, 0);
        brand.addView(label);
        card.addView(brand);
        title = line(card, 28, 500, 16, theme.ink);
        detail = line(card, 17, 400, 8, theme.secondary);
        progress = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        progress.setProgressTintList(ColorStateList.valueOf(theme.accent));
        progress.setMax(1000);
        progress.setVisibility(View.GONE);
        card.addView(progress, -1, dp(20));
        note = line(card, 15, 400, 12, theme.secondary);
        actions = new LinearLayout(this);
        actions.setGravity(Gravity.END);
        actions.setPadding(0, dp(24), 0, 0);
        card.addView(actions, -1, -2);
        setContentView(dim);
        show("Starting receiver", "Checking availability…", "");
        button("Cancel", true, this::finish);
        visible = this;
        String name = Settings.Global.getString(getContentResolver(), "device_name");
        if (name == null || name.trim().isEmpty()) name = "Living Room TV";
        receiver = new LocalSendReceiver(this, name.trim(), this);
        receiver.start();
    }

    private int dp(int n) { return Ui.dp(this, n); }

    private TextView line(LinearLayout parent, int size, int weight, int gap, int ink) {
        TextView text = Ui.text(this, weight, size, ink);
        text.setSingleLine(false);
        text.setMaxLines(2);
        text.setEllipsize(android.text.TextUtils.TruncateAt.END);
        text.setPadding(0, dp(gap), 0, 0);
        parent.addView(text, -1, -2);
        return text;
    }

    private void show(String heading, String description, String hint) {
        title.setText(heading);
        detail.setText(description);
        note.setText(hint);
        progress.setVisibility(View.GONE);
        actions.removeAllViews();
    }

    private void button(String label, boolean focus, Runnable task) {
        TextView b = Ui.text(this, 500, 16, theme.ink);
        b.setText(label);
        b.setGravity(Gravity.CENTER);
        b.setPadding(dp(20), 0, dp(20), 0);
        b.setMinWidth(dp(116));
        b.setFocusable(true);
        b.setOnFocusChangeListener((v, active) -> paintButton(b, active));
        paintButton(b, false);
        b.setOnClickListener(v -> task.run());
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-2, dp(48));
        if (actions.getChildCount() > 0) lp.leftMargin = dp(12);
        actions.addView(b, lp);
        if (focus) b.requestFocus();
    }

    private void paintButton(TextView button, boolean focused) {
        button.setTextColor(focused ? theme.onAccent : theme.ink);
        button.setBackground(Ui.rounded(focused ? theme.accent : theme.surface, dp(16),
                dp(focused ? 3 : 1), focused ? theme.focus : theme.secondary));
    }

    private void ui(Runnable action) {
        MAIN.post(() -> { if (visible == this && !isFinishing()) action.run(); });
    }

    @Override public void waiting(String alias) {
        listening = true;
        ready.countDown();
        ui(() -> {
            show(alias, "Ready to receive · Select this TV in LocalSend",
                    "Trusted networks only · Unencrypted HTTP\nCloses after 5 minutes of inactivity");
            button("Cancel", true, this::finish);
        });
    }

    @Override public void offer(Batch batch) {
        ui(() -> {
            int n = batch.items.size();
            String summary = n + (n == 1 ? " file" : " files") + " · " + Formatter.formatFileSize(this, batch.total);
            String first = batch.items.values().iterator().next().name;
            show("From " + batch.alias, summary + "\n" + first + (n > 1 ? "  +" + (n-1) : ""),
                    "Accept only if you recognize this sender");
            button("Decline", true, () -> {
                actions.removeAllViews();
                batch.decide(false);
            });
            button("Accept", false, () -> {
                show("Receiving files", summary, "Saving in Downloads/Rox");
                progress.setVisibility(View.VISIBLE);
                button("Cancel", true, this::finish);
                batch.decide(true);
            });
        });
    }

    @Override public void progress(long received, long total) {
        ui(() -> {
            if (ended) return;
            progress.setProgress((int)(1000d * received / Math.max(total, 1)));
            detail.setText(Formatter.formatFileSize(this, received) + " of " + Formatter.formatFileSize(this, total));
        });
    }

    @Override public void finished(Batch batch) {
        listening = false;
        ui(() -> {
            ended = true;
            getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            Item image = null;
            for (Item item : batch.items.values()) if (item.image()) { image = item; break; }
            Item selected = image;
            show("Transfer complete", "Saved in Downloads/Rox (app storage)",
                    selected == null ? "" : selected.name);
            button("Done", true, this::finish);
            if (selected != null) button("Use as wallpaper", false, () -> install(selected.saved));
        });
    }

    private void install(File file) {
        show("Setting wallpaper", file.getName(), "");
        new Thread(() -> {
            boolean ok = false;
            try {
                BitmapFactory.Options options = new BitmapFactory.Options();
                options.inJustDecodeBounds = true;
                BitmapFactory.decodeFile(file.getPath(), options);
                if (options.outWidth <= 0 || options.outHeight <= 0) throw new java.io.IOException();
                options.inSampleSize = 1;
                while (options.outWidth / options.inSampleSize > 1920
                        || options.outHeight / options.inSampleSize > 1080) options.inSampleSize *= 2;
                options.inJustDecodeBounds = false;
                Bitmap bitmap = BitmapFactory.decodeFile(file.getPath(), options);
                ByteArrayOutputStream jpeg = new ByteArrayOutputStream();
                if (bitmap != null && bitmap.compress(Bitmap.CompressFormat.JPEG, 90, jpeg)
                        && fits(jpeg.size(), getFilesDir().getUsableSpace())) {
                    File added = Wallpapers.add(this, jpeg.toByteArray());
                    if (added != null) {
                        JSONObject changes = new JSONObject().put("use_wallpaper", true);
                        if ("stock".equals(RuntimeConfig.load(this).wallpaperMode)) changes.put("wallpaper_mode", "mixed");
                        ok = RuntimeConfig.patch(this, changes) != null;
                        Wallpapers.show(this, added.getName().replace(".jpg", ""));
                    }
                }
            } catch (Exception ignored) {}
            String result = ok ? "Wallpaper updated" : "Could not use image. Check the photo album and storage";
            ui(() -> { Toast.makeText(this, result, Toast.LENGTH_LONG).show(); finish(); });
        }, "Rox wallpaper").start();
    }

    @Override public void stopped(String reason) {
        listening = false;
        ready.countDown();
        ui(() -> { Toast.makeText(this, reason, Toast.LENGTH_SHORT).show(); finish(); });
    }

    private void release() {
        if (visible == this) visible = null;
        listening = false;
        ready.countDown();
        if (receiver != null) receiver.close();
    }

    @Override public void finish() {
        release();
        super.finish();
    }

    @Override protected void onPause() {
        super.onPause();
        if (!isFinishing()) finish();
    }

    @Override protected void onDestroy() {
        release();
        super.onDestroy();
    }
}
