package com.rox.controller;

import android.app.Activity;
import android.app.Dialog;
import android.content.res.ColorStateList;
import android.graphics.drawable.ColorDrawable;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.Switch;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;

/**
 * Authenticated, capability-driven in-app TV Settings dialog.
 * Only renders controls the connected TV actually supports and allows programmatic control of
 * (zero Wi-Fi network pickers, Bluetooth pairing, or "Open on TV" shortcuts).
 */
final class TvSettingsDialog {
    private final Activity activity;
    private final UiKit.Colors colors;
    private final TvApi api;
    private final ExecutorService netPool;
    private final boolean hapticsEnabled;
    private final BrightnessControl brightnessCtrl;

    private Dialog dialog;
    private LinearLayout content;
    private TextView statusBanner;
    private boolean suppressing;
    private SeekBar brightSeek;
    private TextView brightReadout;
    private TextView brightScopeNote;
    private boolean brightDragging;
    private BrightnessControl.Observer brightObserver;

    TvSettingsDialog(Activity activity, UiKit.Colors colors, TvApi api,
                     ExecutorService netPool, boolean hapticsEnabled) {
        this(activity, colors, api, netPool, hapticsEnabled, null);
    }

    TvSettingsDialog(Activity activity, UiKit.Colors colors, TvApi api,
                     ExecutorService netPool, boolean hapticsEnabled,
                     BrightnessControl brightnessCtrl) {
        this.activity = activity;
        this.colors = colors;
        this.api = api;
        this.netPool = netPool;
        this.hapticsEnabled = hapticsEnabled;
        this.brightnessCtrl = brightnessCtrl;
    }

    void show() {
        if (activity.isFinishing() || activity.isDestroyed()) return;
        Dialog d = new Dialog(activity, RoxTheme.fullscreenTheme(activity));
        d.requestWindowFeature(Window.FEATURE_NO_TITLE);
        Window w = d.getWindow();
        if (w != null) {
            RoxTheme.applyBars(w, colors);
            w.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT);
            w.setBackgroundDrawable(new ColorDrawable(colors.surface));
        }

        LinearLayout root = new LinearLayout(activity);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackground(RoxTheme.backdrop(colors));

        // Header bar
        LinearLayout header = new LinearLayout(activity);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setPadding(dp(18), dp(18), dp(14), dp(10));

        LinearLayout titleCol = new LinearLayout(activity);
        titleCol.setOrientation(LinearLayout.VERTICAL);
        TextView title = new TextView(activity);
        title.setText("TV Settings");
        title.setTextColor(colors.onSurface);
        title.setTextSize(22);
        title.setTypeface(UiKit.sansBold());
        TextView sub = new TextView(activity);
        sub.setText(api.getHost() + " · Authenticated LAN controls");
        sub.setTextColor(colors.onSurfaceVariant);
        sub.setTextSize(12);
        titleCol.addView(title);
        titleCol.addView(sub);
        header.addView(titleCol, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView refreshBtn = pill("Refresh", colors.surfaceHigh, colors.onSurface, 12, 8);
        refreshBtn.setOnClickListener(v -> {
            UiKit.haptic(activity, hapticsEnabled, true);
            load();
        });
        LinearLayout.LayoutParams rLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        rLp.rightMargin = dp(8);
        header.addView(refreshBtn, rLp);

        TextView closeBtn = pill("Close", colors.secondaryContainer, colors.onSecondaryContainer, 12, 8);
        closeBtn.setOnClickListener(v -> d.dismiss());
        header.addView(closeBtn);
        root.addView(header);

        statusBanner = new TextView(activity);
        statusBanner.setTextSize(12.5f);
        statusBanner.setPadding(dp(14), dp(8), dp(14), dp(8));
        statusBanner.setVisibility(View.GONE);
        LinearLayout.LayoutParams sbLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        sbLp.setMargins(dp(16), 0, dp(16), dp(8));
        root.addView(statusBanner, sbLp);

        ScrollView scroll = new ScrollView(activity);
        content = new LinearLayout(activity);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setPadding(dp(16), dp(4), dp(16), dp(28));
        scroll.addView(content);
        root.addView(scroll, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        d.setOnDismissListener(ignored -> detachBrightnessObserver());
        d.setContentView(root);
        dialog = d;
        d.show();
        load();
    }

    private void detachBrightnessObserver() {
        if (brightnessCtrl != null && brightObserver != null) {
            brightnessCtrl.removeObserver(brightObserver);
        }
        brightObserver = null;
        brightSeek = null;
        brightReadout = null;
        brightScopeNote = null;
        brightDragging = false;
    }

    private void load() {
        content.removeAllViews();
        TextView loading = new TextView(activity);
        loading.setText("Loading TV capabilities...");
        loading.setTextColor(colors.onSurfaceVariant);
        loading.setTextSize(14);
        loading.setPadding(dp(4), dp(16), dp(4), dp(16));
        content.addView(loading);
        showStatus("", false, false);

        safeExec(() -> {
            TvApi.ApiResponse caps = api.settingsCapabilities();
            TvApi.ApiResponse state = caps.code == 404 ? caps : api.settingsState();
            TvSettingsClient.SettingsSnapshot snap = TvSettingsClient.fromResponses(
                    caps.code, caps.json, caps.message(),
                    state.code, state.json, state.message());
            activity.runOnUiThread(() -> {
                if (activity.isFinishing() || activity.isDestroyed() || dialog == null || !dialog.isShowing()) return;
                renderSnapshot(snap);
            });
        });
    }

    private void renderSnapshot(TvSettingsClient.SettingsSnapshot snap) {
        content.removeAllViews();
        if (!snap.isReady()) {
            LinearLayout card = card(22, 22);
            TextView msg = new TextView(activity);
            msg.setText(snap.needsTvUpdate ? TvSettingsClient.UPDATE_MSG : snap.error);
            msg.setTextColor(snap.needsTvUpdate ? colors.warningFg : colors.error);
            msg.setTextSize(14.5f);
            msg.setTypeface(UiKit.sansMedium());
            card.addView(msg);
            if (!snap.needsTvUpdate) {
                TextView retry = pill("Retry", colors.secondaryContainer, colors.onSecondaryContainer, 14, 10);
                retry.setOnClickListener(v -> load());
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                lp.topMargin = dp(12);
                card.addView(retry, lp);
            }
            content.addView(card);
            return;
        }

        suppressing = true;
        detachBrightnessObserver();
        try {
            if (snap.showAudio()) renderAudio(snap);
            if (snap.showDisplay()) renderDisplay(snap);
            if (snap.showHdmiInputs() || snap.showHdmiCec()) renderHdmi(snap);
            if (snap.showNetworkTime() || snap.showSystemPower()) renderNetworkAndSystem(snap);
            if (snap.showApps()) renderApps(snap);
        } finally {
            suppressing = false;
        }
    }

    private void renderAudio(TvSettingsClient.SettingsSnapshot snap) {
        JSONObject audio = snap.state.optJSONObject("audio");
        if (audio == null) return;
        content.addView(sectionHeader("AUDIO"));

        LinearLayout c = card(20, 20);
        int maxVol = Math.max(1, audio.optInt("maxVolume", 15));
        int vol = Math.max(0, Math.min(maxVol, audio.optInt("volume", 0)));

        LinearLayout volTop = new LinearLayout(activity);
        volTop.setOrientation(LinearLayout.HORIZONTAL);
        TextView volLbl = rowTitle("Media volume");
        TextView volRead = new TextView(activity);
        volRead.setText(vol + " / " + maxVol);
        volRead.setTextColor(colors.primary);
        volRead.setTextSize(13);
        volRead.setTypeface(UiKit.sansMedium());
        volTop.addView(volLbl, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        volTop.addView(volRead);
        c.addView(volTop);

        SeekBar sb = new SeekBar(activity);
        sb.setContentDescription("Media volume");
        sb.setMax(maxVol);
        sb.setProgress(vol);
        sb.setProgressTintList(ColorStateList.valueOf(colors.primary));
        sb.setThumbTintList(ColorStateList.valueOf(colors.primary));
        sb.setPadding(0, dp(8), 0, dp(8));
        sb.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar bar, int progress, boolean fromUser) {
                volRead.setText(progress + " / " + maxVol);
            }
            @Override public void onStartTrackingTouch(SeekBar bar) {}
            @Override
            public void onStopTrackingTouch(SeekBar bar) {
                postField("audio", "volume", bar.getProgress(), "Volume set to " + bar.getProgress());
            }
        });
        c.addView(sb, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(48)));

        addDivider(c);
        c.addView(switchRow("Mute audio", audio.optBoolean("muted", false), (checked) ->
                postField("audio", "muted", checked, checked ? "TV muted" : "TV unmuted")));

        if (snap.showUiSounds()) {
            addDivider(c);
            c.addView(switchRow("UI click sounds", audio.optBoolean("uiSounds", true), (checked) ->
                    postField("audio", "uiSounds", checked, checked ? "UI sounds on" : "UI sounds off")));
        }
        content.addView(c);
    }

    private void renderDisplay(TvSettingsClient.SettingsSnapshot snap) {
        JSONObject disp = snap.state.optJSONObject("display");
        if (disp == null) return;
        content.addView(sectionHeader("DISPLAY & ACCESSIBILITY"));

        LinearLayout c = card(20, 20);
        boolean first = true;

        if (snap.showBrightness()) {
            if (snap.hasBrightnessApiV1() && brightnessCtrl != null) {
                BrightnessControl.Snapshot bs = snap.brightnessState();
                if (bs != null) brightnessCtrl.seedFromSnapshotJson(disp.optJSONObject("brightnessState"));
                int curPct = brightnessCtrl.isKnown() ? brightnessCtrl.percent()
                        : (bs != null ? bs.percent : 100);

                LinearLayout bTop = new LinearLayout(activity);
                bTop.setOrientation(LinearLayout.HORIZONTAL);
                bTop.setGravity(Gravity.CENTER_VERTICAL);
                TextView bLbl = rowTitle("TV brightness");
                brightReadout = new TextView(activity);
                brightReadout.setText(brightnessCtrl.isKnown() ? (curPct + "%") : "—");
                brightReadout.setTextColor(colors.primary);
                brightReadout.setTextSize(13);
                brightReadout.setTypeface(UiKit.sansMedium());
                bTop.addView(bLbl, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
                bTop.addView(brightReadout);

                TextView resetBtn = pill("Reset brightness", colors.surfaceHigh, colors.onSurface, 12, 6);
                resetBtn.setTextSize(11.5f);
                resetBtn.setOnClickListener(v -> {
                    UiKit.haptic(activity, hapticsEnabled, true);
                    brightnessCtrl.reset();
                });
                LinearLayout.LayoutParams rstLp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                rstLp.leftMargin = dp(8);
                bTop.addView(resetBtn, rstLp);
                c.addView(bTop);

                brightScopeNote = new TextView(activity);
                brightScopeNote.setTextSize(11.5f);
                brightScopeNote.setTextColor(colors.onSurfaceVariant);
                brightScopeNote.setPadding(0, dp(2), 0, 0);
                c.addView(brightScopeNote);

                brightSeek = new SeekBar(activity);
                brightSeek.setContentDescription("TV brightness");
                brightSeek.setMax(100);
                brightSeek.setProgress(curPct);
                brightSeek.setProgressTintList(ColorStateList.valueOf(colors.primary));
                brightSeek.setThumbTintList(ColorStateList.valueOf(colors.primary));
                brightSeek.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
                    @Override public void onProgressChanged(SeekBar bar, int progress, boolean fromUser) {
                        if (brightReadout != null) brightReadout.setText(progress + "%");
                        if (android.os.Build.VERSION.SDK_INT >= 30) {
                            bar.setStateDescription(progress + "%");
                        }
                        if (fromUser && !suppressing) {
                            if (brightDragging) brightnessCtrl.onUserProgress(progress);
                            else brightnessCtrl.onUserKeyOrA11yChange(progress);
                        }
                    }
                    @Override public void onStartTrackingTouch(SeekBar bar) {
                        brightDragging = true;
                        brightnessCtrl.onUserStartDrag();
                    }
                    @Override public void onStopTrackingTouch(SeekBar bar) {
                        brightDragging = false;
                        brightnessCtrl.onUserStopDrag(bar.getProgress());
                    }
                });
                c.addView(brightSeek, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(48)));

                brightObserver = new BrightnessControl.Observer() {
                    @Override public void onState(int pct, boolean known, String scope, String hw, boolean sending) {
                        activity.runOnUiThread(() -> {
                            if (brightSeek == null || dialog == null || !dialog.isShowing()) return;
                            if (!brightDragging && brightSeek.getProgress() != pct) {
                                boolean prev = suppressing;
                                suppressing = true;
                                try { brightSeek.setProgress(pct); } finally { suppressing = prev; }
                            }
                            if (brightReadout != null) brightReadout.setText(known ? (pct + "%") : "—");
                            if (brightScopeNote != null) {
                                String note = !known ? "Syncing…"
                                        : "overlay".equals(scope) ? "Dimming active over apps"
                                        : "deferred".equals(scope) ? "Applies on Rox Home"
                                        : "launcher".equals(scope) ? "Rox Home dimming active"
                                        : "Clear (100%)";
                                brightScopeNote.setText(sending ? (note + " · Updating…") : note);
                            }
                        });
                    }
                    @Override public void onFeedback(String message, boolean isError) {
                        activity.runOnUiThread(() -> {
                            if (dialog != null && dialog.isShowing()) showStatus(message, isError, true);
                        });
                    }
                    @Override public void onUnauth() {
                        activity.runOnUiThread(() -> {
                            if (dialog != null && dialog.isShowing()) {
                                showStatus("TV is not paired. Reconnect or scan the TV QR code.", true, true);
                            }
                        });
                    }
                };
                brightnessCtrl.addObserver(brightObserver);
                brightnessCtrl.refreshIfStale();
            } else {
                // Legacy TV without brightnessApi=1: label honestly as device-dependent.
                int b = Math.max(10, Math.min(255, disp.optInt("brightness", 128)));
                LinearLayout bTop = new LinearLayout(activity);
                bTop.setOrientation(LinearLayout.HORIZONTAL);
                TextView bLbl = rowTitle("System brightness · device dependent");
                TextView bRead = new TextView(activity);
                bRead.setText(Math.round(b * 100f / 255f) + "%");
                bRead.setTextColor(colors.primary);
                bRead.setTextSize(13);
                bTop.addView(bLbl, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
                bTop.addView(bRead);
                c.addView(bTop);

                SeekBar sb = new SeekBar(activity);
                sb.setContentDescription("System brightness");
                sb.setMax(245);
                sb.setProgress(b - 10);
                sb.setProgressTintList(ColorStateList.valueOf(colors.primary));
                sb.setThumbTintList(ColorStateList.valueOf(colors.primary));
                sb.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
                    @Override public void onProgressChanged(SeekBar bar, int progress, boolean fromUser) {
                        bRead.setText(Math.round((progress + 10) * 100f / 255f) + "%");
                    }
                    @Override public void onStartTrackingTouch(SeekBar bar) {}
                    @Override public void onStopTrackingTouch(SeekBar bar) {
                        int val = bar.getProgress() + 10;
                        postField("display", "brightness", val, "System brightness sent");
                    }
                });
                c.addView(sb, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(48)));
            }
            first = false;
        }

        if (snap.showScreenTimeout()) {
            if (!first) addDivider(c);
            c.addView(rowTitle("Screen timeout"));
            int curMs = disp.optInt("screenTimeoutMs", 300_000);
            int[] vals = {60_000, 120_000, 300_000, 600_000, 1_800_000, Integer.MAX_VALUE};
            String[] labels = {"1m", "2m", "5m", "10m", "30m", "Never"};
            c.addView(chipRow(labels, indexOfInt(vals, curMs), idx ->
                    postField("display", "screenTimeoutMs", vals[idx], "Screen timeout: " + labels[idx])));
            first = false;
        }

        if (snap.showStayAwake()) {
            if (!first) addDivider(c);
            c.addView(switchRow("Stay awake while plugged in", disp.optBoolean("stayAwake", false), checked ->
                    postField("display", "stayAwake", checked, checked ? "Stay awake on" : "Stay awake off")));
            first = false;
        }

        if (snap.showFontScale()) {
            if (!first) addDivider(c);
            c.addView(rowTitle("Font size"));
            double fs = disp.optDouble("fontScale", 1.0);
            double[] fVals = {0.85, 1.0, 1.15, 1.3};
            String[] fLabels = {"Small", "Default", "Large", "XL"};
            c.addView(chipRow(fLabels, indexOfDouble(fVals, fs), idx ->
                    postField("display", "fontScale", fVals[idx], "Font size: " + fLabels[idx])));
            first = false;
        }

        if (snap.showCaptions()) {
            if (!first) addDivider(c);
            c.addView(switchRow("Closed captions", disp.optBoolean("captions", false), checked ->
                    postField("display", "captions", checked, checked ? "Captions enabled" : "Captions disabled")));
            first = false;
        }

        if (snap.showScreensaver()) {
            if (!first) addDivider(c);
            c.addView(switchRow("Screensaver", disp.optBoolean("screensaver", true), checked ->
                    postField("display", "screensaver", checked, checked ? "Screensaver on" : "Screensaver off")));
            first = false;
        }

        if (snap.showAnimScales()) {
            if (!first) addDivider(c);
            c.addView(rowTitle("Animation speed"));
            double cur = disp.optDouble("windowAnimScale", 1.0);
            double[] aVals = {0.0, 0.5, 1.0};
            String[] aLabels = {"Off", "Fast 0.5×", "Normal"};
            c.addView(chipRow(aLabels, indexOfDouble(aVals, cur), idx ->
                    postField("display", "animScale", aVals[idx], "Animations: " + aLabels[idx])));
        }

        content.addView(c);
    }

    private void renderHdmi(TvSettingsClient.SettingsSnapshot snap) {
        JSONObject hdmi = snap.state.optJSONObject("hdmi");
        if (hdmi == null) return;
        content.addView(sectionHeader("HDMI & INPUTS"));

        LinearLayout c = card(20, 20);
        boolean first = true;

        if (snap.showHdmiInputs()) {
            JSONArray inputs = hdmi.optJSONArray("inputs");
            if (inputs != null && inputs.length() > 0) {
                c.addView(rowTitle("Switch input"));
                LinearLayout row = new LinearLayout(activity);
                row.setOrientation(LinearLayout.HORIZONTAL);
                row.setPadding(0, dp(8), 0, dp(4));
                for (int i = 0; i < inputs.length(); i++) {
                    JSONObject it = inputs.optJSONObject(i);
                    if (it == null) continue;
                    String label = it.optString("label", "");
                    boolean conn = it.optBoolean("connected", false);
                    TextView btn = pill(conn ? label + " ●" : label,
                            conn ? colors.secondaryContainer : colors.surfaceHigh,
                            conn ? colors.onSecondaryContainer : colors.onSurface, 12, 8);
                    btn.setOnClickListener(v ->
                            postField("hdmi", "switchInput", label, "Switched to " + label));
                    LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                    lp.rightMargin = dp(8);
                    row.addView(btn, lp);
                }
                android.widget.HorizontalScrollView hsv = new android.widget.HorizontalScrollView(activity);
                hsv.setHorizontalScrollBarEnabled(false);
                hsv.addView(row);
                c.addView(hsv);
                first = false;
            }
        }

        if (snap.showHdmiCec()) {
            if (!first) addDivider(c);
            c.addView(switchRow("HDMI-CEC control", hdmi.optBoolean("cecEnabled", true), checked ->
                    postField("hdmi", "cecEnabled", checked, checked ? "HDMI-CEC enabled" : "HDMI-CEC disabled")));
            addDivider(c);
            c.addView(switchRow("Auto power off devices", hdmi.optBoolean("cecAutoPowerOff", true), checked ->
                    postField("hdmi", "cecAutoPowerOff", checked, "Updated CEC auto power off")));
            addDivider(c);
            c.addView(switchRow("Wake TV from HDMI device", hdmi.optBoolean("cecWakeTv", true), checked ->
                    postField("hdmi", "cecWakeTv", checked, "Updated CEC wake setting")));
        }

        content.addView(c);
    }

    private void renderNetworkAndSystem(TvSettingsClient.SettingsSnapshot snap) {
        JSONObject net = snap.state.optJSONObject("network");
        JSONObject sys = snap.state.optJSONObject("system");
        content.addView(sectionHeader("NETWORK, TIME & SYSTEM"));

        LinearLayout c = card(20, 20);
        boolean first = true;

        if (snap.showPrivateDns() && net != null) {
            c.addView(rowTitle("Private DNS"));
            String mode = net.optString("privateDnsMode", "opportunistic");
            String spec = net.optString("privateDnsSpecifier", "");

            EditText dnsHost = new EditText(activity);
            dnsHost.setHint("e.g. dns.adguard-dns.com");
            dnsHost.setHintTextColor(colors.onSurfaceMuted);
            dnsHost.setTextColor(colors.onSurface);
            dnsHost.setText(spec);
            dnsHost.setSingleLine(true);
            dnsHost.setMinHeight(dp(48));
            dnsHost.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
            dnsHost.setBackground(UiKit.outlined(activity, colors.surfaceLow, 12, colors.outlineVariant, 1));
            dnsHost.setPadding(dp(12), dp(10), dp(12), dp(10));

            LinearLayout customWrap = new LinearLayout(activity);
            customWrap.setOrientation(LinearLayout.HORIZONTAL);
            customWrap.setGravity(Gravity.CENTER_VERTICAL);
            customWrap.setPadding(0, dp(8), 0, 0);
            customWrap.addView(dnsHost, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            TextView saveDns = pill("Save", colors.primary, colors.onPrimary, 14, 10);
            LinearLayout.LayoutParams sdLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            sdLp.leftMargin = dp(8);
            customWrap.addView(saveDns, sdLp);
            customWrap.setVisibility("hostname".equals(mode) ? View.VISIBLE : View.GONE);

            saveDns.setOnClickListener(v -> {
                String h = dnsHost.getText().toString().trim().toLowerCase(Locale.US);
                if (!TvSettingsClient.isValidDnsHostname(h)) {
                    showStatus("Enter a valid DNS hostname (no IP or spaces)", true, true);
                    return;
                }
                JSONObject b = new JSONObject();
                try {
                    b.put("privateDnsMode", "hostname").put("privateDnsSpecifier", h);
                } catch (Exception ignored) {}
                postJson("network", b, "Private DNS set to " + h);
            });

            String[] modes = {"off", "opportunistic", "hostname"};
            String[] labels = {"Off", "Auto", "Custom"};
            int activeIdx = "off".equals(mode) ? 0 : "hostname".equals(mode) ? 2 : 1;
            c.addView(chipRow(labels, activeIdx, idx -> {
                String sel = modes[idx];
                customWrap.setVisibility("hostname".equals(sel) ? View.VISIBLE : View.GONE);
                if (!"hostname".equals(sel)) {
                    JSONObject b = new JSONObject();
                    try {
                        b.put("privateDnsMode", sel).put("privateDnsSpecifier", "");
                    } catch (Exception ignored) {}
                    postJson("network", b, "Private DNS: " + labels[idx]);
                }
            }));
            c.addView(customWrap);
            first = false;
        }

        if (snap.showAutoTime() && net != null) {
            if (!first) addDivider(c);
            c.addView(switchRow("Automatic date & time", net.optBoolean("autoTime", true), checked ->
                    postField("network", "autoTime", checked, "Auto time updated")));
            first = false;
        }

        if (snap.showClock24h() && net != null) {
            if (!first) addDivider(c);
            c.addView(switchRow("Use 24-hour clock", net.optBoolean("use24Hour", false), checked ->
                    postField("network", "use24Hour", checked, checked ? "24-hour clock on" : "12-hour clock on")));
            first = false;
        }

        if (snap.showDeviceName() && sys != null) {
            if (!first) addDivider(c);
            c.addView(rowTitle("TV device name"));
            LinearLayout nameRow = new LinearLayout(activity);
            nameRow.setOrientation(LinearLayout.HORIZONTAL);
            nameRow.setGravity(Gravity.CENTER_VERTICAL);
            nameRow.setPadding(0, dp(8), 0, 0);
            EditText nameInput = new EditText(activity);
            nameInput.setText(sys.optString("deviceName", ""));
            nameInput.setHint("Living Room TV");
            nameInput.setHintTextColor(colors.onSurfaceMuted);
            nameInput.setTextColor(colors.onSurface);
            nameInput.setSingleLine(true);
            nameInput.setMinHeight(dp(48));
            nameInput.setBackground(UiKit.outlined(activity, colors.surfaceLow, 12, colors.outlineVariant, 1));
            nameInput.setPadding(dp(12), dp(10), dp(12), dp(10));
            nameRow.addView(nameInput, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            TextView saveName = pill("Save", colors.secondaryContainer, colors.onSecondaryContainer, 14, 10);
            saveName.setOnClickListener(v -> {
                String n = nameInput.getText().toString().trim();
                if (!TvSettingsClient.isValidDeviceName(n)) {
                    showStatus("Name must be 1–48 letters, numbers, spaces, or _'.-", true, true);
                    return;
                }
                postField("system", "deviceName", n, "TV renamed to " + n);
            });
            LinearLayout.LayoutParams snLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            snLp.leftMargin = dp(8);
            nameRow.addView(saveName, snLp);
            c.addView(nameRow);
            first = false;
        }

        if (snap.showSystemPower()) {
            if (!first) addDivider(c);
            c.addView(rowTitle("Power"));
            LinearLayout pRow = new LinearLayout(activity);
            pRow.setOrientation(LinearLayout.HORIZONTAL);
            pRow.setPadding(0, dp(8), 0, 0);
            TextView sleepBtn = pill("Sleep TV", colors.surfaceHigh, colors.onSurface, 14, 10);
            sleepBtn.setOnClickListener(v -> confirmAction(
                    "Put TV to sleep?",
                    "The TV will enter standby mode immediately.",
                    "Sleep",
                    () -> postField("system", "action", "sleep", "TV going to sleep")));

            TextView rebootBtn = pill("Reboot TV", colors.errorContainer, colors.error, 14, 10);
            rebootBtn.setOnClickListener(v -> confirmAction(
                    "Reboot TV?",
                    "The TV will restart and briefly disconnect from the remote.",
                    "Reboot",
                    () -> postField("system", "action", "reboot", "TV rebooting...")));

            LinearLayout.LayoutParams p1 = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            p1.rightMargin = dp(8);
            pRow.addView(sleepBtn, p1);
            pRow.addView(rebootBtn, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            c.addView(pRow);
        }

        content.addView(c);
    }

    private void renderApps(TvSettingsClient.SettingsSnapshot snap) {
        JSONArray apps = snap.state.optJSONArray("apps");
        if (apps == null || apps.length() == 0) return;
        content.addView(sectionHeader("APPS"));

        LinearLayout c = card(20, 20);
        if (snap.showAppManagement()) {
            TextView clearCache = pill("Trim All TV App Caches", colors.secondaryContainer, colors.onSecondaryContainer, 14, 10);
            clearCache.setOnClickListener(v -> {
                JSONObject b = new JSONObject();
                try { b.put("action", "clear_cache"); } catch (Exception ignored) {}
                postJson("apps", b, "App caches trimmed");
            });
            LinearLayout.LayoutParams ccLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            ccLp.bottomMargin = dp(8);
            c.addView(clearCache, ccLp);
        }

        for (int i = 0; i < apps.length(); i++) {
            JSONObject a = apps.optJSONObject(i);
            if (a == null) continue;
            if (i > 0) addDivider(c);
            String pkg = a.optString("pkg", "");
            String label = a.optString("label", pkg);
            boolean isSys = a.optBoolean("isSystem", true);
            boolean isProt = a.optBoolean("protected", false);
            boolean canUninstall = !isSys && !isProt;

            LinearLayout row = new LinearLayout(activity);
            row.setOrientation(LinearLayout.VERTICAL);
            row.setPadding(0, dp(6), 0, dp(6));

            LinearLayout top = new LinearLayout(activity);
            top.setOrientation(LinearLayout.HORIZONTAL);
            top.setGravity(Gravity.CENTER_VERTICAL);
            LinearLayout txt = new LinearLayout(activity);
            txt.setOrientation(LinearLayout.VERTICAL);
            TextView nm = new TextView(activity);
            nm.setText(label);
            nm.setTextColor(colors.onSurface);
            nm.setTextSize(14);
            nm.setTypeface(UiKit.sansMedium());
            TextView pk = new TextView(activity);
            pk.setText(pkg);
            pk.setTextColor(colors.onSurfaceMuted);
            pk.setTextSize(11);
            txt.addView(nm);
            txt.addView(pk);
            top.addView(txt, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

            if (isSys || isProt) {
                TextView badge = new TextView(activity);
                badge.setText(isSys ? "System" : "Protected");
                badge.setTextColor(colors.onSurfaceVariant);
                badge.setTextSize(10.5f);
                badge.setPadding(dp(8), dp(3), dp(8), dp(3));
                badge.setBackground(UiKit.shape(activity, colors.surfaceHigh, 99));
                top.addView(badge);
            }
            row.addView(top);

            LinearLayout actions = new LinearLayout(activity);
            actions.setOrientation(LinearLayout.HORIZONTAL);
            actions.setPadding(0, dp(8), 0, 0);

            TextView launchBtn = pill("Launch", colors.surfaceHigh, colors.onSurface, 12, 6);
            launchBtn.setTextSize(11.5f);
            launchBtn.setOnClickListener(v -> appAction("launch", pkg, "Launched " + label, false));
            LinearLayout.LayoutParams lp1 = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp1.rightMargin = dp(6);
            actions.addView(launchBtn, lp1);

            if (snap.showAppManagement() && !isProt) {
                TextView stopBtn = pill("Force Stop", colors.surfaceHigh, colors.onSurfaceVariant, 12, 6);
                stopBtn.setTextSize(11.5f);
                stopBtn.setOnClickListener(v -> appAction("force_stop", pkg, "Force-stopped " + label, false));
                LinearLayout.LayoutParams lp2 = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                lp2.rightMargin = dp(6);
                actions.addView(stopBtn, lp2);
            }

            if (snap.showAppManagement() && canUninstall) {
                TextView unBtn = pill("Uninstall", colors.errorContainer, colors.error, 12, 6);
                unBtn.setTextSize(11.5f);
                unBtn.setOnClickListener(v -> confirmAction(
                        "Uninstall " + label + "?",
                        "This removes " + pkg + " and its app data from the TV.",
                        "Uninstall",
                        () -> appAction("uninstall", pkg, "Uninstalled " + label, true)));
                actions.addView(unBtn);
            }
            row.addView(actions);
            c.addView(row);
        }
        content.addView(c);
    }

    private void appAction(String action, String pkg, String okMsg, boolean reloadAfter) {
        JSONObject b = new JSONObject();
        try {
            b.put("action", action).put("pkg", pkg);
        } catch (Exception ignored) {}
        safeExec(() -> {
            TvApi.ApiResponse res = api.postSettings("apps", b);
            activity.runOnUiThread(() -> {
                if (activity.isFinishing() || activity.isDestroyed() || dialog == null || !dialog.isShowing()) return;
                if (res.isOk()) {
                    UiKit.haptic(activity, hapticsEnabled, true);
                    showStatus(okMsg, false, true);
                    if (reloadAfter) load();
                } else {
                    showStatus(res.message(), true, true);
                }
            });
        });
    }

    private void postField(String section, String key, Object val, String okMsg) {
        if (suppressing) return;
        JSONObject b = new JSONObject();
        try {
            b.put(key, val);
        } catch (Exception ignored) {}
        postJson(section, b, okMsg);
    }

    private void postJson(String section, JSONObject body, String okMsg) {
        safeExec(() -> {
            TvApi.ApiResponse res = api.postSettings(section, body);
            activity.runOnUiThread(() -> {
                if (activity.isFinishing() || activity.isDestroyed() || dialog == null || !dialog.isShowing()) return;
                if (res.isOk()) {
                    UiKit.haptic(activity, hapticsEnabled, true);
                    showStatus(okMsg, false, true);
                } else {
                    showStatus(res.message(), true, true);
                }
            });
        });
    }

    private void safeExec(Runnable r) {
        if (netPool == null || netPool.isShutdown() || activity.isFinishing() || activity.isDestroyed()) return;
        try {
            netPool.execute(r);
        } catch (java.util.concurrent.RejectedExecutionException ignored) {
        }
    }

    private void confirmAction(String title, String message, String confirmLabel, Runnable onConfirm) {
        RoxTheme.alert(activity)
                .setTitle(title)
                .setMessage(message)
                .setNegativeButton("Cancel", null)
                .setPositiveButton(confirmLabel, (d, which) -> onConfirm.run())
                .show();
    }

    private void showStatus(String msg, boolean isError, boolean visible) {
        if (statusBanner == null) return;
        if (!visible || msg.isEmpty()) {
            statusBanner.setVisibility(View.GONE);
            return;
        }
        statusBanner.setText(msg);
        statusBanner.setTextColor(isError ? colors.error : colors.green);
        statusBanner.setBackground(UiKit.shape(activity,
                isError ? colors.errorContainer : colors.surfaceHigh, 12));
        statusBanner.setVisibility(View.VISIBLE);
    }

    private interface BoolCb {
        void onChange(boolean checked);
    }

    private interface IndexCb {
        void onSelect(int idx);
    }

    private View switchRow(String label, boolean checked, BoolCb cb) {
        LinearLayout row = new LinearLayout(activity);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(0, dp(6), 0, dp(6));
        TextView tv = rowTitle(label);
        row.addView(tv, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        Switch sw = new Switch(activity);
        sw.setChecked(checked);
        sw.setContentDescription(label);
        RoxTheme.styleSwitch(sw);
        sw.setOnCheckedChangeListener((b, c) -> {
            if (!suppressing) cb.onChange(c);
        });
        row.addView(sw);
        return row;
    }

    private View chipRow(String[] labels, int initialIdx, IndexCb cb) {
        LinearLayout row = new LinearLayout(activity);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setPadding(0, dp(8), 0, dp(4));
        List<TextView> chips = new ArrayList<>();
        for (int i = 0; i < labels.length; i++) {
            final int idx = i;
            boolean active = idx == initialIdx;
            TextView chip = pill(labels[i],
                    active ? colors.primary : colors.surfaceHigh,
                    active ? colors.onPrimary : colors.onSurface, 12, 7);
            chip.setTextSize(12);
            chip.setSelected(active);
            chip.setOnClickListener(v -> {
                for (int j = 0; j < chips.size(); j++) {
                    boolean sel = j == idx;
                    chips.get(j).setSelected(sel);
                    chips.get(j).setBackground(UiKit.ripple(activity,
                            sel ? colors.primary : colors.surfaceHigh, 99, colors.ripple));
                    chips.get(j).setTextColor(sel ? colors.onPrimary : colors.onSurface);
                }
                cb.onSelect(idx);
            });
            chips.add(chip);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.rightMargin = dp(6);
            row.addView(chip, lp);
        }
        android.widget.HorizontalScrollView hsv = new android.widget.HorizontalScrollView(activity);
        hsv.setHorizontalScrollBarEnabled(false);
        hsv.addView(row);
        return hsv;
    }

    private TextView sectionHeader(String text) {
        TextView tv = new TextView(activity);
        tv.setText(text);
        tv.setTextColor(colors.primary);
        tv.setTextSize(11.5f);
        tv.setTypeface(UiKit.sansMedium());
        tv.setLetterSpacing(0.06f);
        tv.setPadding(dp(4), dp(18), 0, dp(6));
        return tv;
    }

    private LinearLayout card(float topDp, float bottomDp) {
        LinearLayout ll = new LinearLayout(activity);
        ll.setOrientation(LinearLayout.VERTICAL);
        ll.setBackground(UiKit.shapeRadii(activity, colors.surfaceContainer, topDp, bottomDp));
        ll.setPadding(dp(16), dp(14), dp(16), dp(14));
        return ll;
    }

    private void addDivider(LinearLayout parent) {
        View d = new View(activity);
        d.setBackgroundColor(colors.outlineVariant);
        d.setAlpha(0.35f);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, Math.max(1, dp(0.75f)));
        lp.topMargin = dp(8);
        lp.bottomMargin = dp(8);
        parent.addView(d, lp);
    }

    private TextView rowTitle(String text) {
        TextView tv = new TextView(activity);
        tv.setText(text);
        tv.setTextColor(colors.onSurface);
        tv.setTextSize(14.5f);
        tv.setTypeface(UiKit.sansMedium());
        return tv;
    }

    private TextView pill(String text, int bg, int fg, float hPadDp, float vPadDp) {
        TextView tv = new TextView(activity);
        tv.setText(text);
        tv.setTextColor(fg);
        tv.setTextSize(12.5f);
        tv.setTypeface(UiKit.sansMedium());
        tv.setGravity(Gravity.CENTER);
        tv.setMinHeight(dp(48));
        tv.setMinWidth(dp(48));
        tv.setPadding(dp(hPadDp), dp(vPadDp), dp(hPadDp), dp(vPadDp));
        tv.setBackground(UiKit.ripple(activity, bg, 99, colors.ripple));
        return tv;
    }

    private int dp(float v) {
        return UiKit.dp(activity, v);
    }

    private static int indexOfInt(int[] arr, int val) {
        for (int i = 0; i < arr.length; i++) if (arr[i] == val) return i;
        return -1;
    }

    private static int indexOfDouble(double[] arr, double val) {
        int best = 0;
        double bestDiff = Double.MAX_VALUE;
        for (int i = 0; i < arr.length; i++) {
            double d = Math.abs(arr[i] - val);
            if (d < bestDiff) {
                bestDiff = d;
                best = i;
            }
        }
        return best;
    }
}
