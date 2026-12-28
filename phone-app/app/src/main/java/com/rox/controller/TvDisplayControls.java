package com.rox.controller;

import android.view.View;
import android.widget.LinearLayout;
import android.widget.TextView;

import org.json.JSONException;
import org.json.JSONObject;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Serial, read-before-write updates for the launcher's full-replacement /api/config endpoint. */
final class TvDisplayControls {
    private final MainActivity activity;
    private final TvApi api;
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private LinearLayout selectors;
    private TextView status;
    private volatile int generation;

    TvDisplayControls(MainActivity activity, TvApi api) {
        this.activity = activity;
        this.api = api;
    }

    LinearLayout build() {
        UiKit.Colors colors = activity.palette();
        LinearLayout panel = new LinearLayout(activity);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setBackground(UiKit.shape(activity, colors.surfaceContainer, 22));
        int inset = UiKit.dp(activity, 16);
        panel.setPadding(inset, 0, inset, inset);
        selectors = new LinearLayout(activity);
        selectors.setOrientation(LinearLayout.VERTICAL);
        panel.addView(selectors);
        status = new TextView(activity);
        status.setTextColor(colors.onSurfaceVariant);
        status.setTextSize(13);
        status.setPadding(0, UiKit.dp(activity, 12), 0, 0);
        status.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        panel.addView(status);
        display(null, false, "Loading TV settings…");
        return panel;
    }

    private void display(JSONObject config, boolean roxSupported, String message) {
        selectors.removeAllViews();
        boolean ready = TvDisplayConfig.supported(config);
        boolean enabled = ready && config.optBoolean("use_wallpaper", true);
        TvDisplayConfig.Mode[] modes = TvDisplayConfig.supportedModes(roxSupported);
        TvDisplayConfig.Mode selected = enabled ? TvDisplayConfig.Mode.parse(config.opt(TvDisplayConfig.MODE)) : null;
        if (selected == TvDisplayConfig.Mode.ROX && !roxSupported) selected = TvDisplayConfig.Mode.MIXED;
        AppearanceControls.addSelector(activity, selectors, "Wallpaper mode", modes,
                selected, mode -> mode.label, mode -> request(TvDisplayConfig.wallpaper(mode)));
        AppearanceControls.addSelector(activity, selectors, "Inactivity screensaver", TvDisplayConfig.Timeout.values(),
                ready ? TvDisplayConfig.Timeout.parse(config.opt(TvDisplayConfig.TIMEOUT)) : null,
                TvDisplayConfig.Timeout::label, timeout -> request(TvDisplayConfig.timeout(timeout)));
        enableChoices(ready);
        status.setText(!ready ? message : !enabled ? "Select a mode to turn on TV wallpapers."
                : roxSupported
                    ? "Own shows your photos. Stock shows built-in scenes. Mixed alternates both. Rox shows Rox Studio (Adaptive)."
                    : "Own shows your photos. Stock shows built-in scenes. Mixed alternates both.");
    }

    private void enableChoices(boolean enabled) {
        for (int i = 0; i < selectors.getChildCount(); i++) {
            if (selectors.getChildAt(i) instanceof android.widget.RadioGroup group) {
                for (int j = 0; j < group.getChildCount(); j++) group.getChildAt(j).setEnabled(enabled);
            }
        }
    }

    void refresh() { request(null); }
    void syncAppearance(Appearance choice) { request(TvDisplayConfig.appearance(choice)); }

    private void request(TvDisplayConfig.Edit edit) {
        TvApi peer = api.pairedSnapshot();
        if (worker.isShutdown() || peer == null) return;
        int request = ++generation;
        if (edit != null) {
            enableChoices(false);
            status.setText("Saving TV settings…");
        }
        worker.execute(() -> {
            if (!current(peer) || (edit == null && request != generation)) return;
            TvApi.ApiResponse response = exchange(peer, edit);
            activity.runOnUiThread(() -> {
                if (request != generation || !current(peer)) return;
                boolean ok = response != null && response.isOk();
                JSONObject config = ok ? response.json.optJSONObject("config") : null;
                boolean roxSupported = ok && TvDisplayConfig.roxSupported(response.json);
                display(config, roxSupported, ok || (response != null && response.code == 404)
                        ? "Update the TV launcher to use these settings."
                        : "TV unavailable. Refresh to reload its settings.");
            });
        });
    }

    private boolean current(TvApi peer) {
        return !worker.isShutdown() && api.samePairing(peer);
    }

    private TvApi.ApiResponse exchange(TvApi peer, TvDisplayConfig.Edit edit) {
        // Serialize with wizard apply and undo too. Never POST defaults after a failed GET.
        synchronized (api) {
            TvApi.ApiResponse read = peer.getTvConfig();
            if (edit == null || !read.isOk() || !current(peer)) return read;
            try {
                boolean roxSupported = TvDisplayConfig.roxSupported(read.json);
                JSONObject next = TvDisplayConfig.merge(read.json.optJSONObject("config"), edit, roxSupported);
                return next == null ? read : peer.postTvConfig(next);
            } catch (JSONException malformed) {
                return null;
            }
        }
    }

    void close() { worker.shutdownNow(); }
}
