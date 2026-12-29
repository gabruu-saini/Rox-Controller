package com.rox.controller.tv;

import android.animation.Animator;
import android.animation.AnimatorListenerAdapter;
import android.bluetooth.BluetoothAdapter;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.graphics.Outline;
import android.graphics.drawable.StateListDrawable;
import android.media.AudioManager;
import android.os.Looper;
import android.provider.Settings;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewOutlineProvider;
import android.view.animation.DecelerateInterpolator;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;

/** Quick controls and a separate D-pad page for appearance, rotation and idle behavior. */
final class SettingsTray {

    interface Host {
        void launch(Intent i);
        void openInputs();
        void nextWallpaper();
        /** the photo timer changed: reschedule the rotation */
        void wallpaperTimerChanged();
        void saveTrayChange(Runnable task);
        default void openQrPair() {}
        default void openReceiveFiles() {}
        default void rememberTrayOrigin(String key) {}
    }

    /** Photo timer choices, seconds. */
    private static final int[] TIMERS = {15, 30, 60, 300, 900};
    private static final int TRACK_LEFT_DP = 46, TRACK_RIGHT_DP = 66;
    // Two columns per row at most; reserve a separate index range for the subpage.
    private static final int APPEARANCE_PAGE = 100;
    private static final Integer[] TIMEOUTS = {0, 120, 300, 600, 900};
    private static final String[] STYLES = {"material3", "ios_glass"};
    private static final String[] MODES = {"system", "light", "dark"};
    private static final String[] FINISHES = {"frosted", "liquid"};
    private static final String[] SOURCES = {"own", "mixed", "stock", "rox"};

    final View scrim;
    final FrameLayout panel;
    private final Context c;
    private final Host host;
    private final SharedPreferences prefs;
    private final AudioManager audio;
    private final int panelW, margin, pad;
    private final TvTheme theme;
    private RuntimeConfig.Config config;
    private final ScrollView viewport;
    private final LinearLayout content;
    private boolean appearance, saving;
    private int appearanceRow;
    private int openGeneration;
    private boolean watchdogBusy;
    private boolean watchdogSavedOn;
    private View focused;
    private final List<Choice> choices = new ArrayList<>();
    private final List<String> cellKeys = new ArrayList<>();

    private static final class Bar {
        final View row;
        final View track;
        final View fill;
        final ImageView icon;
        final TextView text;

        Bar(View row, View track, View fill, ImageView icon, TextView text) {
            this.row = row;
            this.track = track;
            this.fill = fill;
            this.icon = icon;
            this.text = text;
        }

        void update(float fraction, int iconRes, String label) {
            float clamped = Math.max(0f, Math.min(1f, fraction));
            int tw = track.getWidth();
            if (tw > 0) {
                FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) fill.getLayoutParams();
                lp.width = Math.round(tw * clamped);
                fill.setLayoutParams(lp);
            }
            icon.setImageResource(iconRes);
            text.setText(label);
        }
    }

    /** focusable cells by row; the volume and brightness sliders are rows of their own */
    private final List<View[]> rows = new ArrayList<>();
    private int row, col;
    private Bar volumeBar, brightnessBar;
    private View watchdogRow;
    private ImageView wifiCircle, btCircle;
    private TextView brightnessHint, wifiSub, btSub, timerSub, historySub, watchdogSub;
    private String wifiText;
    private boolean wifiConnected;
    private boolean open;
    private long lastBrightnessRepeatMs;
    private Runnable watchdogRefreshTask;
    private final ScrimLifecycle scrimLifecycle = new ScrimLifecycle();
    private final BrightnessEngine.Listener brightnessListener;

    /** Pure-Java scrim & listener lifecycle helper testable on the host JVM. */
    static final class ScrimLifecycle {
        private boolean open;
        private boolean closingFade;
        private boolean listenerAttached;
        private int fadeGeneration;
        private int scrimAlpha = BrightnessPolicy.TRAY_SCRIM_ALPHA;
        private boolean appearancePage;

        boolean isOpen() { return open; }
        boolean isClosingFade() { return closingFade; }
        boolean isListenerAttached() { return listenerAttached; }
        int scrimAlpha() { return scrimAlpha; }
        boolean isAppearancePage() { return appearancePage; }

        void setAppearancePage(boolean appearance) {
            this.appearancePage = appearance;
        }

        void beginOpen(Runnable attachListener) {
            if (open) return;
            open = true;
            fadeGeneration++;
            closingFade = false;
            if (!listenerAttached) {
                listenerAttached = true;
                if (attachListener != null) attachListener.run();
            }
        }

        boolean applyBrightness(BrightnessPolicy.Snapshot snap, boolean beforeDimIncrease,
                                java.util.function.IntConsumer applyScrim,
                                java.util.function.Consumer<BrightnessPolicy.Snapshot> applyBar) {
            if (snap == null || (!open && !closingFade)) return false;
            int alpha = scrimAlphaFor(snap);
            scrimAlpha = alpha;
            if (applyScrim != null) applyScrim.accept(alpha);
            if (!beforeDimIncrease && open && !appearancePage && applyBar != null) {
                applyBar.accept(snap);
            }
            return true;
        }

        int beginClose() {
            if (!open) return -1;
            open = false;
            closingFade = true;
            return ++fadeGeneration;
        }

        int activeFadeGeneration() {
            return closingFade ? fadeGeneration : -1;
        }

        boolean finishCloseFade(int gen, Runnable detachListener) {
            if (gen != fadeGeneration || !closingFade) return false;
            closingFade = false;
            if (listenerAttached) {
                listenerAttached = false;
                if (detachListener != null) detachListener.run();
            }
            return true;
        }
    }

    SettingsTray(Context c, int W, int H, Host host) {
        this.c = c;
        this.host = host;
        config = RuntimeConfig.load(c);
        theme = TvTheme.of(c);
        prefs = c.getSharedPreferences("home", Context.MODE_PRIVATE);
        audio = (AudioManager) c.getSystemService(Context.AUDIO_SERVICE);
        margin = Math.min(dp(24), H / 30);
        panelW = Math.min(dp(390), W - 2 * margin);
        pad = dp(18);

        scrim = new View(c);
        scrim.setBackgroundColor(0x57000000);
        scrim.setVisibility(View.GONE);
        scrim.addOnAttachStateChangeListener(new View.OnAttachStateChangeListener() {
            @Override public void onViewAttachedToWindow(View v) {}
            @Override public void onViewDetachedFromWindow(View v) {
                int fadeGen = scrimLifecycle.activeFadeGeneration();
                if (fadeGen >= 0) finishCloseFade(fadeGen);
            }
        });

        panel = new FrameLayout(c);
        panel.setVisibility(View.GONE);
        panel.setElevation(dp(16));
        panel.setBackground(theme.panel(c, 24));
        panel.setOutlineProvider(new ViewOutlineProvider() {
            @Override public void getOutline(View v, Outline o) {
                o.setRoundRect(0, 0, v.getWidth(), v.getHeight(), dp(24));
            }
        });
        panel.setClipToOutline(true);
        FrameLayout.LayoutParams plp = new FrameLayout.LayoutParams(panelW, H - 2 * margin, Gravity.END | Gravity.TOP);
        plp.topMargin = margin;
        plp.rightMargin = margin;
        panel.setLayoutParams(plp);

        viewport = new ScrollView(c);
        viewport.setVerticalScrollBarEnabled(false);
        panel.addView(viewport, new FrameLayout.LayoutParams(-1, -1));
        content = new LinearLayout(c);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setPadding(pad, pad, pad, dp(20));
        content.setClipToPadding(false);
        content.setClipChildren(false);
        viewport.addView(content, new ScrollView.LayoutParams(-1, -2));
        brightnessListener = new BrightnessEngine.Listener() {
            @Override public void onBeforeSnapshot(BrightnessPolicy.Snapshot upcoming) {
                if (Looper.myLooper() == Looper.getMainLooper()) {
                    handleBrightnessUpdate(upcoming, true);
                } else {
                    final int gen = openGeneration;
                    panel.post(() -> {
                        if (gen == openGeneration) handleBrightnessUpdate(upcoming, true);
                    });
                }
            }

            @Override public void onSnapshot(BrightnessPolicy.Snapshot snap) {
                if (Looper.myLooper() == Looper.getMainLooper()) {
                    handleBrightnessUpdate(snap, false);
                } else {
                    final int gen = openGeneration;
                    panel.post(() -> {
                        if (gen == openGeneration) handleBrightnessUpdate(snap, false);
                    });
                }
            }
        };
    }

    private void handleBrightnessUpdate(BrightnessPolicy.Snapshot snap, boolean beforeDimIncrease) {
        scrimLifecycle.applyBrightness(snap, beforeDimIncrease,
                alpha -> {
                    if (scrim != null) scrim.setBackgroundColor((alpha & 0xFF) << 24);
                },
                s -> {
                    if (!appearance && brightnessBar != null) applyBrightnessSnapshot(s);
                });
    }

    private void showPage(boolean appearance, int targetRow, int targetCol) {
        showPage(appearance, targetRow, targetCol, null);
    }

    private void showPage(boolean appearance, int targetRow, int targetCol, String targetKey) {
        this.appearance = appearance;
        scrimLifecycle.setAppearancePage(appearance);
        focused = null;
        content.removeAllViews();
        rows.clear();
        choices.clear();
        cellKeys.clear();
        TextView title = Ui.text(c, 600, 23, theme.ink);
        title.setText(appearance ? "Appearance & wallpaper" : "Quick settings");
        content.addView(title);
        if (appearance) {
            buildAppearance();
        } else {
            buildQuickControls();
        }
        int total = cellKeys.size();
        int flat = -1;
        if (targetKey != null && !targetKey.isEmpty()) {
            String fallbackKey = "glass_finish".equals(targetKey) && !theme.glass ? "theme_mode" : targetKey;
            flat = FocusGraph.restore(cellKeys.toArray(new String[0]), fallbackKey, -1);
            if (flat < 0 && "glass_finish".equals(targetKey)) {
                flat = FocusGraph.restore(cellKeys.toArray(new String[0]), "theme_mode", 0);
            }
        }
        if (flat >= 0) {
            setRowColFromFlat(flat);
        } else {
            row = targetRow < 0 ? appearanceRow : Math.max(0, Math.min(targetRow, rows.size() - 1));
            col = Math.max(0, Math.min(targetCol, rows.get(row).length - 1));
            flat = flatIndex(row, col);
        }
        FocusLinks.bind(rows, Math.max(0, Math.min(flat, total - 1)), open);
        focus();
        updateScrimForDim(BrightnessEngine.get(c).snapshot());
        if (!appearance && open) {
            refreshWatchdogAsync(false);
        }
    }

    private int flatIndex(int rIdx, int cIdx) {
        int idx = 0;
        for (int r = 0; r < rIdx && r < rows.size(); r++) idx += rows.get(r).length;
        return idx + cIdx;
    }

    private void setRowColFromFlat(int flat) {
        int acc = 0;
        for (int r = 0; r < rows.size(); r++) {
            int w = rows.get(r).length;
            if (flat < acc + w) {
                row = r;
                col = flat - acc;
                return;
            }
            acc += w;
        }
        row = Math.max(0, rows.size() - 1);
        col = 0;
    }

    private int[] rowWidths() {
        int[] w = new int[rows.size()];
        for (int i = 0; i < rows.size(); i++) w[i] = rows.get(i).length;
        return w;
    }

    String currentCellKey() {
        if (!open || rows.isEmpty()) return "";
        int flat = flatIndex(row, col);
        return flat >= 0 && flat < cellKeys.size() ? cellKeys.get(flat) : "";
    }

    private void buildQuickControls() {
        int inner = panelW - 2 * pad, gap = dp(10), half = (inner - gap) / 2;
        TextView[] sub = new TextView[1];
        ImageView[] circle = new ImageView[1];
        View wifi = tile(R.drawable.ic_wifi, "Wi-Fi", sub, circle);
        wifiSub = sub[0];
        wifiCircle = circle[0];
        wifi.setOnClickListener(v -> launchWithOrigin("wifi", Settings.ACTION_WIFI_SETTINGS));
        View bt = tile(R.drawable.ic_bluetooth, "Bluetooth", sub, circle);
        btSub = sub[0];
        btCircle = circle[0];
        bt.setOnClickListener(v -> launchWithOrigin("bluetooth", Settings.ACTION_BLUETOOTH_SETTINGS));
        View inputs = tile(R.drawable.ic_input, "Inputs", sub, circle);
        sub[0].setText("HDMI · AV");
        inputs.setOnClickListener(v -> { host.rememberTrayOrigin("inputs"); close(); host.openInputs(); });
        View off = tile(R.drawable.ic_power, "Turn off", sub, circle);
        sub[0].setText("Screen off");
        off.setOnClickListener(v -> sleep());
        addRow(content, dp(12), dp(54), half, gap, new String[]{"wifi", "bluetooth"}, wifi, bt);
        addRow(content, dp(7), dp(54), half, gap, new String[]{"inputs", "power"}, inputs, off);

        volumeBar = makeBar(R.drawable.ic_volume);
        volumeBar.row.setOnClickListener(v -> {
            audio.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_TOGGLE_MUTE, 0);
            refreshVolume();
        });
        addRow(content, dp(9), dp(44), inner, 0, new String[]{"volume"}, volumeBar.row);

        brightnessBar = makeBar(R.drawable.ic_brightness);
        brightnessBar.row.setOnClickListener(v -> onBrightnessCenter());
        addRow(content, dp(8), dp(44), inner, 0, new String[]{"brightness"}, brightnessBar.row);

        brightnessHint = Ui.text(c, 400, 12, theme.secondary);
        brightnessHint.setFocusable(false);
        brightnessHint.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        brightnessHint.setPadding(dp(14), dp(4), dp(14), 0);
        content.addView(brightnessHint, new LinearLayout.LayoutParams(-1, -2));

        View display = cell(R.drawable.ic_image, "Appearance & wallpaper", sub, true);
        sub[0].setText("Style, slideshow and screensaver");
        appearanceRow = rows.size();
        display.setOnClickListener(v -> showPage(true, 0, 0));
        addRow(content, dp(10), dp(54), inner, 0, new String[]{"appearance"}, display);

        View receive = cell(R.drawable.ic_receive, "Receive Files (LocalSend)", null, true);
        receive.setOnClickListener(v -> {
            host.rememberTrayOrigin("receive");
            close();
            host.openReceiveFiles();
        });
        addRow(content, dp(7), dp(48), inner, 0, new String[]{"receive"}, receive);

        View watchdog = cell(R.drawable.ic_settings, "Keep Rox as Home", sub, false);
        watchdogRow = watchdog;
        watchdogSub = sub[0];
        watchdogSub.setText("Checking…");
        watchdog.setContentDescription("Keep Rox as Home, checking status");
        watchdog.setOnClickListener(v -> toggleWatchdog());
        addRow(content, dp(7), dp(56), inner, 0, new String[]{"watchdog"}, watchdog);

        View next = cell(R.drawable.ic_image, "Next photo", null, false);
        next.setOnClickListener(v -> host.nextWallpaper());
        View timer = cell(R.drawable.ic_timer, "Change every", sub, false);
        timerSub = sub[0];
        timer.setOnClickListener(v -> {
            int now = timerSeconds(), seconds = TIMERS[0];
            for (int t : TIMERS) if (t > now) { seconds = t; break; }
            prefs.edit().putInt("wallpaper_seconds", seconds).apply();
            timerSub.setText(timerLabel(seconds));
            host.wallpaperTimerChanged();
        });
        addRow(content, dp(28), dp(50), half, gap, new String[]{"next_photo", "timer"}, next, timer);

        View history = cell(R.drawable.ic_delete, "Clear watch history", sub, false);
        historySub = sub[0];
        history.setOnClickListener(v -> {
            new Thread(() -> PlayHistory.clear(c.getApplicationContext())).start();
            historySub.setText("Cleared");
        });
        addRow(content, dp(8), dp(50), inner, 0, new String[]{"clear_history"}, history);

        View qrPair = cell(R.drawable.ic_wifi, "Pair phone", null, true);
        qrPair.setOnClickListener(v -> { host.rememberTrayOrigin("pair_phone"); close(); host.openQrPair(); });
        View all = cell(R.drawable.ic_settings, "All settings", null, true);
        all.setOnClickListener(v -> launchWithOrigin("all_settings", Settings.ACTION_SETTINGS));
        addRow(content, dp(8), dp(46), half, gap, new String[]{"pair_phone", "all_settings"}, qrPair, all);
        refresh();
    }

    private void toggleWatchdog() {
        if (watchdogBusy) return;
        boolean desired = !watchdogSavedOn;
        setWatchdogState(desired);
    }

    private void setWatchdogState(boolean desired) {
        HomeWatchdog wd = HomeWatchdog.shared();
        if (wd == null) {
            applyWatchdogFallback();
            return;
        }
        watchdogBusy = true;
        int gen = openGeneration;
        if (watchdogSub != null) watchdogSub.setText("Checking…");
        host.saveTrayChange(() -> {
            HomeWatchdog.Reply rep = wd.setEnabled(desired);
            panel.post(() -> {
                if (!open || appearance || gen != openGeneration) return;
                watchdogBusy = false;
                applyWatchdogReply(rep);
            });
        });
    }

    private void refreshWatchdogAsync(boolean reschedule) {
        HomeWatchdog wd = HomeWatchdog.shared();
        if (wd == null) {
            applyWatchdogFallback();
            return;
        }
        if (watchdogBusy) return;
        int gen = openGeneration;
        host.saveTrayChange(() -> {
            HomeWatchdog.Reply rep = wd.status();
            panel.post(() -> {
                if (!open || appearance || gen != openGeneration) return;
                applyWatchdogReply(rep);
                if (reschedule) scheduleWatchdogRefresh();
            });
        });
        scheduleWatchdogRefresh();
    }

    private void scheduleWatchdogRefresh() {
        cancelWatchdogRefresh();
        if (!open || appearance) return;
        int gen = openGeneration;
        watchdogRefreshTask = () -> {
            if (!open || appearance || gen != openGeneration) return;
            refreshWatchdogAsync(true);
        };
        panel.postDelayed(watchdogRefreshTask, 45_000L);
    }

    private void cancelWatchdogRefresh() {
        if (watchdogRefreshTask != null) {
            panel.removeCallbacks(watchdogRefreshTask);
            watchdogRefreshTask = null;
        }
    }

    private void applyWatchdogFallback() {
        watchdogBusy = false;
        boolean stored = RuntimeConfig.watchdogEnabled(c);
        watchdogSavedOn = stored;
        if (watchdogSub != null) {
            watchdogSub.setText("Unavailable · tvd isn’t running. Home won’t be changed.");
        }
        if (watchdogRow != null) {
            watchdogRow.setContentDescription("Keep Rox as Home. " + (stored ? "On, " : "Off, ")
                    + "Unavailable, tvd isn't running. Home won't be changed.");
        }
    }

    private void applyWatchdogReply(HomeWatchdog.Reply rep) {
        if (rep == null || rep.body == null || watchdogSub == null || watchdogRow == null) {
            applyWatchdogFallback();
            return;
        }
        JSONObject o = rep.body;
        boolean en = Boolean.TRUE.equals(o.opt("enabled"));
        boolean act = Boolean.TRUE.equals(o.opt("active"));
        String status = o.optString("status", "");
        String last = o.optString("last_result", "never");
        String auto = o.optString("auto_start", "unknown");
        watchdogSavedOn = en;
        String text;
        if ("tvd_unavailable_fallback".equals(status)) {
            text = "Unavailable · tvd isn’t running. Home won’t be changed.";
        } else if ("sync_pending".equals(status)) {
            text = "Sync pending";
        } else if (en && act) {
            if ("error".equals(last) || "denied".equals(last)) {
                text = "Check failed";
            } else if ("unsupported".equals(auto)) {
                text = "Active · Auto-start unsupported";
            } else {
                text = "Active";
            }
        } else {
            text = "Off";
        }
        watchdogSub.setText(text);
        watchdogRow.setContentDescription("Keep Rox as Home. " + text);
    }

    private void launchWithOrigin(String originKey, String action) {
        host.rememberTrayOrigin(originKey);
        close();
        host.launch(new Intent(action));
    }

    private void sleep() {
        close();
        new Thread(() -> {
            try {
                TvdClient tvd = TvdClient.shared();
                if (tvd != null && tvd.power("sleep").handled) return;
                LocalAdb.shell(c, "input keyevent KEYCODE_SLEEP");
            } catch (Exception ignored) {
            }
        }).start();
    }

    private void buildAppearance() {
        TextView hint = Ui.text(c, 400, 14, theme.secondary);
        hint.setText("Left or right to change · Back to return");
        content.addView(hint, margins(-1, -2, dp(6), 0));
        addChoice("UI style", "ui_style", STYLES, new String[]{"Material 3", "iOS Glass"});
        addChoice("Theme mode", "theme_mode", MODES, new String[]{"System", "Light", "Dark"});
        if (theme.glass) {
            addChoice("Glass finish", "glass_finish", FINISHES, new String[]{"Frosted", "Liquid"});
        }
        addChoice("Wallpaper mode", "wallpaper_mode", SOURCES, new String[]{"Own", "Mixed", "Stock", "Rox Studio (Adaptive)"});
        addChoice("Screensaver", "screensaver_timeout_sec", TIMEOUTS, new String[]{"Off", "2 min", "5 min", "10 min", "15 min"});
        refreshChoices();
    }

    private void addChoice(String name, String key, Object[] values, String[] labels) {
        boolean stacked = "wallpaper_mode".equals(key);
        LinearLayout cell = new LinearLayout(c);
        cell.setTag((float) dp(16));
        TextView value;
        if (stacked) {
            cell.setOrientation(LinearLayout.VERTICAL);
            cell.setGravity(Gravity.CENTER_VERTICAL);
            cell.setPadding(dp(16), dp(10), dp(16), dp(10));
            TextView label = Ui.text(c, 500, 15, theme.ink);
            label.setText(name);
            cell.addView(label);
            LinearLayout valRow = new LinearLayout(c);
            valRow.setOrientation(LinearLayout.HORIZONTAL);
            valRow.setGravity(Gravity.CENTER_VERTICAL);
            valRow.addView(arrow(180), new LinearLayout.LayoutParams(dp(22), dp(22)));
            value = Ui.text(c, 600, 15, theme.ink);
            value.setGravity(Gravity.CENTER);
            value.setSingleLine(false);
            value.setMaxLines(2);
            valRow.addView(value, new LinearLayout.LayoutParams(0, -2, 1f));
            valRow.addView(arrow(0), new LinearLayout.LayoutParams(dp(22), dp(22)));
            cell.addView(valRow, margins(-1, -2, dp(6), 0));
        } else {
            cell.setGravity(Gravity.CENTER_VERTICAL);
            cell.setPadding(dp(16), 0, dp(8), 0);
            TextView label = Ui.text(c, 500, 16, theme.ink);
            label.setText(name);
            cell.addView(label, new LinearLayout.LayoutParams(0, -2, 1));
            cell.addView(arrow(180), new LinearLayout.LayoutParams(dp(22), dp(22)));
            value = Ui.text(c, 600, 16, theme.ink);
            value.setGravity(Gravity.CENTER);
            cell.addView(value, new LinearLayout.LayoutParams(dp(100), -2));
            cell.addView(arrow(0), new LinearLayout.LayoutParams(dp(22), dp(22)));
        }
        Choice choice = new Choice(key, values, labels, value);
        cell.setOnClickListener(v -> choice.change(1));
        choices.add(choice);
        int h = stacked ? dp(76) : dp(58);
        addRow(content, dp(choices.size() == 1 ? 20 : 10), h, panelW - 2 * pad, 0, new String[]{key}, cell);
    }

    private ImageView arrow(int rotation) {
        ImageView arrow = new ImageView(c);
        arrow.setImageResource(R.drawable.ic_chevron);
        arrow.setRotation(rotation);
        arrow.setColorFilter(theme.secondary);
        return arrow;
    }

    private void refreshChoices() {
        JSONObject snapshot = RuntimeConfig.toJson(config);
        for (Choice choice : choices) choice.refresh(snapshot);
    }

    private final class Choice {
        final String key;
        final Object[] values;
        final String[] labels;
        final TextView value;
        int index;

        Choice(String key, Object[] values, String[] labels, TextView value) {
            this.key = key;
            this.values = values;
            this.labels = labels;
            this.value = value;
        }

        void refresh(JSONObject snapshot) {
            Object current = snapshot.opt(key);
            for (int i = 0; i < labels.length; i++) {
                if (values[i].equals(current)) index = i;
            }
            if ("wallpaper_mode".equals(key) && "mixed".equals(current)
                    && Wallpapers.userPhotos(c).isEmpty()) {
                value.setText("Mixed · Rox Studio (Adaptive)");
            } else {
                value.setText(labels[index]);
            }
        }

        void change(int direction) {
            if (saving) return;
            int next = (index + direction + labels.length) % labels.length;
            JSONObject patch = new JSONObject();
            try {
                patch.put(key, values[next]);
                if ("wallpaper_mode".equals(key)) patch.put("use_wallpaper", true);
            } catch (JSONException impossible) {
                throw new IllegalStateException(impossible);
            }
            saving = true;
            host.saveTrayChange(() -> {
                RuntimeConfig.Config result = RuntimeConfig.patch(c.getApplicationContext(), patch);
                panel.post(() -> {
                    saving = false;
                    if (result == null && open) {
                        Toast.makeText(c, "Could not save settings", Toast.LENGTH_SHORT).show();
                    }
                });
            });
        }
    }

    void onConfigChanged(RuntimeConfig.Config cfg) {
        config = cfg;
        if (!open) return;
        if (appearance) refreshChoices();
        else timerSub.setText(timerLabel(timerSeconds()));
    }

    /** Preserve the currently highlighted control through a style or theme recreation. */
    int savedPosition() {
        return open ? (appearance ? APPEARANCE_PAGE : 0) + row * 2 + col : -1;
    }

    void restorePosition(int position) {
        restorePosition(position, null);
    }

    void restorePosition(int position, String key) {
        if (position >= 0 || (key != null && !key.isEmpty())) {
            openAt(Math.max(0, position), false, key);
        }
    }

    boolean isOpen() {
        return open;
    }

    void open() {
        openAt(0, true, null);
    }

    void openAtKey(String key) {
        openAt(0, true, key);
    }

    private void openAt(int position, boolean animate, String targetKey) {
        if (open) return;
        open = true;
        openGeneration++;
        cancelWatchdogRefresh();
        BrightnessEngine engine = BrightnessEngine.get(c);
        scrimLifecycle.beginOpen(() -> engine.addListener(brightnessListener));
        scrim.animate().setListener(null).cancel();
        panel.animate().setListener(null).cancel();
        engine.setTrayOpen(true);
        updateScrimForDim(engine.snapshot());
        scrim.setVisibility(View.VISIBLE);
        panel.setVisibility(View.VISIBLE);
        showPage(position >= APPEARANCE_PAGE, (position % APPEARANCE_PAGE) / 2, position % 2, targetKey);
        scrim.setAlpha(animate ? 0f : 1f);
        panel.setTranslationX(animate ? panelW + margin : 0);
        panel.setAlpha(animate ? 0.6f : 1f);
        if (animate) {
            scrim.animate().alpha(1f).setDuration(180).start();
            panel.animate().translationX(0).alpha(1f).setDuration(240)
                    .setInterpolator(new DecelerateInterpolator(2.2f))
                    .withEndAction(() -> {
                        panel.invalidate();
                        if (open && focused != null) FocusLinks.focus(focused);
                    }).start(); // align glass after the slide
        } else {
            if (focused != null) FocusLinks.focus(focused);
        }
        try {
            c.registerReceiver(volumeReceiver, new IntentFilter("android.media.VOLUME_CHANGED_ACTION"));
        } catch (Exception ignored) {
        }
    }

    void close() {
        final int fadeGen = scrimLifecycle.beginClose();
        if (fadeGen < 0) return;
        open = false;
        openGeneration++;
        watchdogBusy = false;
        cancelWatchdogRefresh();
        // Keep brightness listener attached through the 200 ms close fade; detach on end/cancel.
        BrightnessEngine.get(c).setTrayOpen(false);
        try {
            c.unregisterReceiver(volumeReceiver);
        } catch (Exception ignored) {
        }
        scrim.animate().setListener(null).cancel();
        panel.animate().setListener(null).cancel();
        scrim.animate().alpha(0f).setDuration(200).setListener(new AnimatorListenerAdapter() {
            @Override public void onAnimationEnd(Animator animation) {
                finishCloseFade(fadeGen);
            }
            @Override public void onAnimationCancel(Animator animation) {
                finishCloseFade(fadeGen);
            }
        }).start();
        panel.animate().translationX(panelW + margin).alpha(0.6f).setDuration(240)
                .setInterpolator(new DecelerateInterpolator(1.5f))
                .withEndAction(() -> {
                    if (!open) panel.setVisibility(View.GONE);
                }).start();
    }

    private void finishCloseFade(int fadeGen) {
        scrimLifecycle.finishCloseFade(fadeGen, () -> {
            BrightnessEngine.get(c).removeListener(brightnessListener);
            if (!open && scrim != null) scrim.setVisibility(View.GONE);
        });
    }

    /** Called by HomeActivity whenever the network changes. */
    void setWifi(String text, boolean connected) {
        wifiText = text;
        wifiConnected = connected;
        if (appearance || wifiSub == null) return;
        wifiSub.setText(text);
        setCircle(wifiCircle, connected);
    }

    // ---------------------------------------------------------------- keys

    void onKey(int k, boolean select, boolean repeat) {
        if (!open || rows.isEmpty()) return;
        View[] r = rows.get(row);
        int flat = flatIndex(row, col);
        int[] widths = rowWidths();
        if (FocusLinks.isBackKey(k)) {
            if (!repeat) {
                FocusGraph.BackAction action = FocusGraph.back(
                        appearance ? FocusGraph.Surface.TRAY_APPEARANCE : FocusGraph.Surface.TRAY_QUICK);
                if (action == FocusGraph.BackAction.RETURN_TO_APPEARANCE_ROW) {
                    showPage(false, -1, 0, "appearance");
                } else {
                    close();
                }
            }
            return;
        }
        switch (k) {
            case KeyEvent.KEYCODE_DPAD_UP:
                setRowColFromFlat(FocusGraph.neighbor(widths, flat, FocusGraph.UP));
                break;
            case KeyEvent.KEYCODE_DPAD_DOWN:
                setRowColFromFlat(FocusGraph.neighbor(widths, flat, FocusGraph.DOWN));
                break;
            case KeyEvent.KEYCODE_DPAD_LEFT:
            case KeyEvent.KEYCODE_DPAD_RIGHT:
                int dir = k == KeyEvent.KEYCODE_DPAD_LEFT ? -1 : 1;
                if (appearance) {
                    if (!repeat) choices.get(row).change(dir);
                    return;
                }
                if (volumeBar != null && r[0] == volumeBar.row) {
                    volume(dir);
                    return;
                }
                if (brightnessBar != null && r[0] == brightnessBar.row) {
                    long now = android.os.SystemClock.uptimeMillis();
                    if (repeat && now - lastBrightnessRepeatMs < 80L) return;
                    lastBrightnessRepeatMs = now;
                    stepBrightness(dir * 5);
                    return;
                }
                if (r[0] == watchdogRow) {
                    return; // Left/Right stay on Keep Rox as Home; never toggle on direction.
                }
                setRowColFromFlat(FocusGraph.neighbor(widths, flat,
                        dir < 0 ? FocusGraph.LEFT : FocusGraph.RIGHT));
                break;
            default:
                if (select && FocusGraph.acceptPress(true, repeat ? 1 : 0)) r[col].performClick();
                return;
        }
        focus();
    }

    // ---------------------------------------------------------------- state

    int timerSeconds() {
        return prefs.getInt("wallpaper_seconds", config.wallpaperSeconds);
    }

    private static String timerLabel(int s) {
        return s < 60 ? s + " seconds" : s / 60 + (s == 60 ? " minute" : " minutes");
    }

    private void refresh() {
        setWifi(wifiText == null ? "Offline" : wifiText, wifiConnected);
        BluetoothAdapter ba = BluetoothAdapter.getDefaultAdapter();
        boolean btOn = false;
        try {
            btOn = ba != null && ba.isEnabled();
        } catch (SecurityException unavailable) {
            ba = null;
        }
        btSub.setText(ba == null ? "Not available" : btOn ? "On" : "Off");
        setCircle(btCircle, btOn);
        timerSub.setText(timerLabel(timerSeconds()));
        historySub.setText("Remove recently played titles");
        refreshVolume();
        applyBrightnessSnapshot(BrightnessEngine.get(c).snapshot());
    }

    static int scrimAlphaFor(BrightnessPolicy.Snapshot snap) {
        int activeDim = (snap == null || snap.scope == BrightnessPolicy.Scope.OFF
                || snap.scope == BrightnessPolicy.Scope.DEFERRED) ? 0 : snap.dimAlpha;
        return BrightnessPolicy.trayScrimAlpha(activeDim);
    }

    static boolean needsBrightnessClear(BrightnessPolicy.Snapshot snap, boolean hwOwned) {
        if (snap == null) return hwOwned;
        return snap.percent < 100
                || hwOwned
                || snap.hardware == BrightnessPolicy.Hardware.WRITTEN
                || snap.hardware == BrightnessPolicy.Hardware.PENDING
                || snap.hardware == BrightnessPolicy.Hardware.UNCERTAIN;
    }

    private void updateScrimForDim(BrightnessPolicy.Snapshot snap) {
        if (scrim == null) return;
        int alpha = scrimAlphaFor(snap);
        scrim.setBackgroundColor((alpha & 0xFF) << 24);
    }

    private void stepBrightness(int delta) {
        BrightnessEngine engine = BrightnessEngine.get(c);
        int next = BrightnessPolicy.clampPercent(engine.snapshot().percent + delta);
        BrightnessPolicy.Result res = engine.setPercent(next, false);
        if (res.snapshot != null) applyBrightnessSnapshot(res.snapshot);
    }

    private void onBrightnessCenter() {
        BrightnessEngine engine = BrightnessEngine.get(c);
        BrightnessPolicy.Snapshot snap = engine.snapshot();
        if (needsBrightnessClear(snap, engine.hasHardwareOwnership())) {
            BrightnessPolicy.Result res = engine.reset(false);
            if (res.snapshot != null) applyBrightnessSnapshot(res.snapshot);
            return;
        }
        if (engine.canOfferOverlayGrant()) {
            engine.requestOverlayGrant();
            return;
        }
        if (!engine.hasOverlayPermission() && engine.wasOverlayGrantAttempted()) {
            Intent perm = new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    android.net.Uri.parse("package:" + c.getPackageName()));
            try {
                if (perm.resolveActivity(c.getPackageManager()) != null) {
                    host.rememberTrayOrigin("brightness");
                    close();
                    host.launch(perm);
                }
            } catch (Throwable ignored) {}
        }
    }

    private void applyBrightnessSnapshot(BrightnessPolicy.Snapshot snap) {
        if (appearance || brightnessBar == null || snap == null) return;
        updateScrimForDim(snap);
        int p = snap.percent;
        brightnessBar.update(p / 100f, R.drawable.ic_brightness, p + "%");
        String scopeDesc = snap.scope == BrightnessPolicy.Scope.LAUNCHER ? ", Rox Home only"
                : snap.scope == BrightnessPolicy.Scope.DEFERRED ? ", applies on Rox Home" : "";
        brightnessBar.row.setContentDescription("TV brightness, " + p + " percent" + scopeDesc
                + ", Left or Right to change, OK to reset");
        if (brightnessHint != null) {
            BrightnessEngine engine = BrightnessEngine.get(c);
            String hint;
            if (p < 100) {
                hint = snap.scope == BrightnessPolicy.Scope.OVERLAY
                        ? "Left/Right to change · OK to reset"
                        : "Applies on Rox Home · OK to reset";
            } else if (needsBrightnessClear(snap, engine.hasHardwareOwnership())) {
                hint = "OK to reset";
            } else if (engine.canOfferOverlayGrant()) {
                hint = "OK to enable dimming over apps";
            } else if (!engine.hasOverlayPermission() && engine.wasOverlayGrantAttempted()) {
                hint = "Overlay permission off · OK for settings";
            } else {
                hint = "Left/Right to change · OK to reset";
            }
            brightnessHint.setText(hint);
        }
    }

    private final BroadcastReceiver volumeReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context x, Intent i) {
            refreshVolume();
        }
    };

    private void volume(int dir) {
        int max = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC);
        int now = audio.getStreamVolume(AudioManager.STREAM_MUSIC);
        int step = Math.max(1, max / 20);
        audio.setStreamVolume(AudioManager.STREAM_MUSIC, Math.max(0, Math.min(max, now + dir * step)), 0);
        refreshVolume();
    }

    private void refreshVolume() {
        if (appearance || volumeBar == null) return;
        int max = Math.max(1, audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC));
        int now = audio.getStreamVolume(AudioManager.STREAM_MUSIC);
        boolean muted = audio.isStreamMute(AudioManager.STREAM_MUSIC) || now == 0;
        float f = muted ? 0f : now / (float) max;
        volumeBar.update(f, muted ? R.drawable.ic_volume_off : R.drawable.ic_volume,
                muted ? "Muted" : Math.round(f * 100) + "%");
    }

    // ---------------------------------------------------------------- look

    private void focus() {
        View next = rows.get(row)[col];
        if (next == focused) return;
        if (focused != null) {
            focused.setSelected(false);
            focused.animate().scaleX(1).scaleY(1).setDuration(120).start();
        }
        focused = next;
        next.setSelected(true);
        if (open) FocusLinks.focus(next);
        next.animate().scaleX(1.025f).scaleY(1.025f).setDuration(130).start();
        // Keep the focus ring visible on smaller windows and with larger system text.
        next.post(() -> {
            if (next != focused) return;
            View strip = (View) next.getParent();
            int y = viewport.getScrollY();
            if (row == 0) viewport.scrollTo(0, 0);
            else if (strip.getTop() < y + dp(10)) viewport.scrollTo(0, strip.getTop() - dp(10));
            else {
                int extraBottom = (brightnessBar != null && next == brightnessBar.row && brightnessHint != null)
                        ? brightnessHint.getHeight() + dp(4) : 0;
                if (strip.getBottom() + extraBottom > y + viewport.getHeight() - dp(10)) {
                    viewport.scrollTo(0, strip.getBottom() + extraBottom - viewport.getHeight() + dp(10));
                }
            }
        });
    }

    private void setCircle(ImageView circle, boolean on) {
        circle.setBackground(Ui.rounded(on ? theme.accent : theme.surface, dp(17), 0, 0));
        circle.setColorFilter(on ? theme.onAccent : theme.ink);
    }

    private View tile(int icon, String label, TextView[] subOut, ImageView[] circleOut) {
        // Control Centre tile: round toggle on the left, name and state on the right
        LinearLayout t = new LinearLayout(c);
        t.setOrientation(LinearLayout.HORIZONTAL);
        t.setGravity(Gravity.CENTER_VERTICAL);
        t.setPadding(dp(12), 0, dp(10), 0);
        t.setTag((float) dp(20));
        ImageView ic = new ImageView(c);
        ic.setImageResource(icon);
        ic.setPadding(dp(8), dp(8), dp(8), dp(8));
        setCircle(ic, false);
        t.addView(ic, new LinearLayout.LayoutParams(dp(34), dp(34)));
        LinearLayout texts = new LinearLayout(c);
        texts.setOrientation(LinearLayout.VERTICAL);
        TextView l = Ui.text(c, 600, 15, theme.ink);
        l.setText(label);
        texts.addView(l);
        TextView s = Ui.text(c, 400, 12, theme.secondary);
        s.setEllipsize(android.text.TextUtils.TruncateAt.END);
        texts.addView(s, margins(-1, -2, dp(3), 0));
        LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(0, -2, 1f);
        tlp.leftMargin = dp(10);
        t.addView(texts, tlp);
        subOut[0] = s;
        circleOut[0] = ic;
        return t;
    }

    private View cell(int icon, String label, TextView[] subOut, boolean chevron) {
        LinearLayout r = new LinearLayout(c);
        r.setOrientation(LinearLayout.HORIZONTAL);
        r.setGravity(Gravity.CENTER_VERTICAL);
        r.setPadding(dp(14), 0, dp(12), 0);
        r.setTag((float) dp(16));
        ImageView ic = new ImageView(c);
        ic.setImageResource(icon);
        ic.setColorFilter(theme.ink);
        r.addView(ic, new LinearLayout.LayoutParams(dp(20), dp(20)));
        LinearLayout texts = new LinearLayout(c);
        texts.setOrientation(LinearLayout.VERTICAL);
        TextView l = Ui.text(c, 500, 15, theme.ink);
        l.setText(label);
        l.setEllipsize(android.text.TextUtils.TruncateAt.END);
        texts.addView(l);
        if (subOut != null) {
            TextView s = Ui.text(c, 400, 12, theme.secondary);
            s.setEllipsize(android.text.TextUtils.TruncateAt.END);
            texts.addView(s, margins(-2, -2, dp(2), 0));
            subOut[0] = s;
        }
        LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(0, -2, 1f);
        tlp.leftMargin = dp(12);
        r.addView(texts, tlp);
        if (chevron) {
            ImageView ch = new ImageView(c);
            ch.setImageResource(R.drawable.ic_chevron);
            ch.setColorFilter(theme.secondary);
            r.addView(ch, new LinearLayout.LayoutParams(dp(18), dp(18)));
        }
        return r;
    }

    private Bar makeBar(int initialIcon) {
        FrameLayout s = new FrameLayout(c);
        s.setTag((float) dp(22));
        // Keep the label and glyph off the moving fill so contrast never changes mid-step.
        FrameLayout track = new FrameLayout(c);
        track.setBackground(Ui.rounded((theme.ink & 0x00FFFFFF) | 0x30000000, dp(4), 0, 0));
        FrameLayout.LayoutParams bar = new FrameLayout.LayoutParams(-1, dp(8), Gravity.CENTER_VERTICAL);
        bar.leftMargin = dp(TRACK_LEFT_DP);
        bar.rightMargin = dp(TRACK_RIGHT_DP);
        s.addView(track, bar);
        View fill = new View(c);
        fill.setBackground(Ui.rounded(theme.accent, dp(4), 0, 0));
        track.addView(fill, new FrameLayout.LayoutParams(0, -1));
        ImageView icon = new ImageView(c);
        icon.setImageResource(initialIcon);
        icon.setColorFilter(theme.ink);
        FrameLayout.LayoutParams ilp = new FrameLayout.LayoutParams(dp(20), dp(20), Gravity.CENTER_VERTICAL);
        ilp.leftMargin = dp(14);
        s.addView(icon, ilp);
        TextView text = Ui.text(c, 600, 14, theme.ink);
        FrameLayout.LayoutParams vlp = new FrameLayout.LayoutParams(-2, -2, Gravity.CENTER_VERTICAL | Gravity.END);
        vlp.rightMargin = dp(16);
        s.addView(text, vlp);
        Bar holder = new Bar(s, track, fill, icon, text);
        track.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) -> {
            if (r - l != or - ol && open && !appearance) {
                if (holder == volumeBar) refreshVolume();
                else if (holder == brightnessBar) applyBrightnessSnapshot(BrightnessEngine.get(c).snapshot());
            }
        });
        return holder;
    }

    private void addRow(LinearLayout parent, int top, int h, int cellW, int gap, String[] keys, View... cells) {
        LinearLayout r = new LinearLayout(c);
        r.setOrientation(LinearLayout.HORIZONTAL);
        r.setClipChildren(false);
        for (int i = 0; i < cells.length; i++) {
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(cellW, h);
            if (i > 0) lp.leftMargin = gap;
            View cell = cells[i];
            float radius = (Float) cell.getTag();
            StateListDrawable states = new StateListDrawable();
            states.addState(new int[]{android.R.attr.state_selected},
                    Ui.rounded(theme.surface, radius, dp(3), theme.focus));
            states.addState(new int[0], Ui.rounded((theme.ink & 0x00FFFFFF) | 0x14000000, radius, 0, 0));
            cell.setBackground(states);
            r.addView(cell, lp);
            cellKeys.add(keys != null && i < keys.length ? keys[i] : ("cell_" + cellKeys.size()));
        }
        parent.addView(r, margins(-1, -2, top, 0));
        parent.setClipChildren(false);
        rows.add(cells);
    }

    private static LinearLayout.LayoutParams margins(int w, int h, int top, int left) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(w, h);
        lp.topMargin = top;
        lp.leftMargin = left;
        return lp;
    }

    private int dp(float v) {
        return Ui.dp(c, v);
    }
}
