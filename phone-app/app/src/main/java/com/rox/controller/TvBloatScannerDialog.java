package com.rox.controller;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.Dialog;
import android.content.SharedPreferences;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.drawable.ColorDrawable;
import android.os.Handler;
import android.os.Looper;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Interactive bottom-sheet Bloatware Scanner dialog usable both standalone (More -> Advanced)
 * and from the Setup Wizard. All toggles default strictly to OFF; protected packages display a
 * non-toggleable LOCKED badge. Applied disables merge into RollbackSnapshot v2.
 */
final class TvBloatScannerDialog {

    private final Activity activity;
    private final UiKit.Colors colors;
    private final SharedPreferences prefs;
    private final String tvHost;
    private final int tvPort;
    private final AiAssistant.Config aiCfg;
    private final Runnable onApplied;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService worker = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "rox-bloat-scan");
        t.setDaemon(true);
        return t;
    });

    private Dialog dialog;
    private TextView sourceBadge;
    private TextView noteTv;
    private LinearLayout listBox;
    private ProgressBar spinner;
    private TextView applyBtn;
    private TvProfile scannedProfile;
    private List<TvBloatScanner.ScanItem> currentItems = new ArrayList<>();
    private volatile boolean closed;

    TvBloatScannerDialog(Activity activity, UiKit.Colors colors, SharedPreferences prefs,
                         String tvHost, int tvPort, AiAssistant.Config aiCfg, Runnable onApplied) {
        this.activity = activity;
        this.colors = colors;
        this.prefs = prefs;
        this.tvHost = tvHost == null ? "" : tvHost.trim();
        this.tvPort = (tvPort >= 1 && tvPort <= 65535) ? tvPort : AdbTransport.DEFAULT_PORT;
        this.aiCfg = aiCfg;
        this.onApplied = onApplied;
    }

    static void show(Activity activity, UiKit.Colors colors, SharedPreferences prefs,
                     String tvHost, int tvPort, AiAssistant.Config aiCfg, Runnable onApplied) {
        if (activity == null || activity.isFinishing()) return;
        new TvBloatScannerDialog(activity, colors, prefs, tvHost, tvPort, aiCfg, onApplied).open();
    }

    private void open() {
        dialog = new Dialog(activity, android.R.style.Theme_DeviceDefault_Dialog_NoActionBar);
        dialog.setOnDismissListener(d -> {
            closed = true;
            worker.shutdownNow();
        });

        LinearLayout root = new LinearLayout(activity);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackground(UiKit.shapeRadii(activity, colors.surfaceContainer, 24, 0));
        root.setPadding(dp(18), dp(16), dp(18), dp(18));

        // Header
        LinearLayout head = new LinearLayout(activity);
        head.setOrientation(LinearLayout.HORIZONTAL);
        head.setGravity(Gravity.CENTER_VERTICAL);
        TextView title = new TextView(activity);
        title.setText("Bloatware Scanner");
        title.setTextColor(colors.onSurface);
        title.setTextSize(18f);
        title.setTypeface(UiKit.sansBold());
        head.addView(title, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        sourceBadge = chip("Scanning…", colors.secondaryContainer, colors.onSecondaryContainer);
        LinearLayout.LayoutParams sbLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        sbLp.rightMargin = dp(8);
        head.addView(sourceBadge, sbLp);

        TextView closeBtn = new TextView(activity);
        closeBtn.setText("✕");
        closeBtn.setTextColor(colors.onSurfaceVariant);
        closeBtn.setTextSize(16f);
        closeBtn.setGravity(Gravity.CENTER);
        closeBtn.setBackground(UiKit.ripple(activity, colors.surfaceHigh, 99, 0x22FFFFFF));
        closeBtn.setOnClickListener(v -> dialog.dismiss());
        head.addView(closeBtn, new LinearLayout.LayoutParams(dp(34), dp(34)));
        root.addView(head);

        noteTv = new TextView(activity);
        noteTv.setText("Every toggle starts OFF. Protected system apps stay LOCKED and all disables are reversible via Undo.");
        noteTv.setTextColor(colors.onSurfaceVariant);
        noteTv.setTextSize(12f);
        noteTv.setPadding(0, dp(6), 0, dp(10));
        root.addView(noteTv);

        spinner = new ProgressBar(activity);
        LinearLayout.LayoutParams spLp = new LinearLayout.LayoutParams(dp(32), dp(32));
        spLp.gravity = Gravity.CENTER_HORIZONTAL;
        spLp.topMargin = dp(18);
        spLp.bottomMargin = dp(18);
        root.addView(spinner, spLp);

        ScrollView sv = new ScrollView(activity);
        listBox = new LinearLayout(activity);
        listBox.setOrientation(LinearLayout.VERTICAL);
        sv.addView(listBox);
        root.addView(sv, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        LinearLayout footer = new LinearLayout(activity);
        footer.setOrientation(LinearLayout.HORIZONTAL);
        footer.setPadding(0, dp(12), 0, 0);

        TextView rescanBtn = pill("Rescan", colors.surfaceHigh, colors.onSurface);
        rescanBtn.setOnClickListener(v -> runScan());
        LinearLayout.LayoutParams rsLp = new LinearLayout.LayoutParams(0, dp(44), 1f);
        rsLp.rightMargin = dp(8);
        footer.addView(rescanBtn, rsLp);

        applyBtn = pill("Disable Selected (0)", colors.primary, colors.onPrimary);
        applyBtn.setEnabled(false);
        applyBtn.setAlpha(0.45f);
        applyBtn.setOnClickListener(v -> confirmApply());
        footer.addView(applyBtn, new LinearLayout.LayoutParams(0, dp(44), 1.6f));
        root.addView(footer);

        dialog.setContentView(root);
        Window w = dialog.getWindow();
        if (w != null) {
            w.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
            w.setGravity(Gravity.BOTTOM);
            int maxH = (int) (activity.getResources().getDisplayMetrics().heightPixels * 0.85f);
            w.setLayout(WindowManager.LayoutParams.MATCH_PARENT, maxH);
        }
        dialog.show();
        runScan();
    }

    private void runScan() {
        spinner.setVisibility(View.VISIBLE);
        listBox.removeAllViews();
        sourceBadge.setText("Scanning…");
        updateApplyButton();
        worker.execute(() -> {
            try {
                TvProfile profile = TvBloatScanner.readProfileOverAdb(activity, prefs, tvHost, tvPort);
                TvBloatScanner.ScanReport report = TvBloatScanner.scan(
                        profile.apps, profile, aiCfg, AiAssistant::callJsonPrompt);
                main.post(() -> {
                    if (closed || !dialog.isShowing()) return;
                    scannedProfile = profile;
                    currentItems = new ArrayList<>(report.items);
                    spinner.setVisibility(View.GONE);
                    sourceBadge.setText(report.sourceLabel);
                    if (!report.note.isEmpty()) {
                        noteTv.setText(report.note + " All toggles start OFF.");
                    } else {
                        noteTv.setText("Found " + countCategory(TvBloatScanner.Category.SAFE_TO_DISABLE)
                                + " safe candidate(s), " + countCategory(TvBloatScanner.Category.CAUTION)
                                + " caution, " + countCategory(TvBloatScanner.Category.LOCKED) + " locked.");
                    }
                    renderList();
                });
            } catch (Exception e) {
                main.post(() -> {
                    if (closed || !dialog.isShowing()) return;
                    spinner.setVisibility(View.GONE);
                    sourceBadge.setText("ADB offline");
                    noteTv.setText("Could not connect to TV ADB (" + tvHost + ":" + tvPort
                            + "). Enable USB/Network or Wireless Debugging in TV Developer Options, or pair via Setup Wizard.");
                    TextView errTv = new TextView(activity);
                    errTv.setText("Error: " + (e.getMessage() == null ? "connection refused" : e.getMessage()));
                    errTv.setTextColor(colors.error);
                    errTv.setTextSize(12.5f);
                    errTv.setPadding(dp(8), dp(12), dp(8), dp(12));
                    listBox.addView(errTv);
                });
            }
        });
    }

    private void renderList() {
        listBox.removeAllViews();
        if (currentItems.isEmpty()) {
            TextView empty = new TextView(activity);
            empty.setText("No system packages returned by the TV.");
            empty.setTextColor(colors.onSurfaceVariant);
            empty.setTextSize(13f);
            empty.setPadding(dp(8), dp(18), dp(8), dp(18));
            listBox.addView(empty);
            return;
        }
        TvBloatScanner.Category lastCat = null;
        for (TvBloatScanner.ScanItem item : currentItems) {
            if (item.category != lastCat) {
                lastCat = item.category;
                TextView hdr = new TextView(activity);
                hdr.setText(headerFor(lastCat));
                hdr.setTextColor(colors.onSurfaceMuted);
                hdr.setTextSize(11f);
                hdr.setTypeface(UiKit.sansBold());
                hdr.setLetterSpacing(0.08f);
                hdr.setPadding(dp(4), dp(12), dp(4), dp(6));
                listBox.addView(hdr);
            }
            LinearLayout row = buildRow(item);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.bottomMargin = dp(6);
            listBox.addView(row, lp);
        }
        updateApplyButton();
    }

    private LinearLayout buildRow(TvBloatScanner.ScanItem item) {
        LinearLayout card = new LinearLayout(activity);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(UiKit.shape(activity, colors.surfaceLow, 14));
        card.setPadding(dp(12), dp(10), dp(10), dp(10));

        LinearLayout top = new LinearLayout(activity);
        top.setOrientation(LinearLayout.HORIZONTAL);
        top.setGravity(Gravity.CENTER_VERTICAL);

        LinearLayout meta = new LinearLayout(activity);
        meta.setOrientation(LinearLayout.VERTICAL);
        TextView lbl = new TextView(activity);
        lbl.setText(item.label);
        lbl.setTextColor(colors.onSurface);
        lbl.setTextSize(13.5f);
        lbl.setTypeface(UiKit.sansMedium());
        meta.addView(lbl);

        TextView pkgTv = new TextView(activity);
        pkgTv.setText(item.pkg);
        pkgTv.setTextColor(colors.onSurfaceMuted);
        pkgTv.setTextSize(11f);
        pkgTv.setSingleLine(true);
        pkgTv.setEllipsize(TextUtils.TruncateAt.MIDDLE);
        meta.addView(pkgTv);
        top.addView(meta, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        if (item.locked) {
            item.setSelected(false);
            top.addView(chip("🛡 LOCKED", colors.primaryContainer, colors.onPrimaryContainer));
        } else if (item.category == TvBloatScanner.Category.KEEP) {
            item.setSelected(false);
            top.addView(chip("KEEP", colors.surfaceHigh, colors.onSurfaceVariant));
        } else {
            Switch sw = new Switch(activity);
            int[][] states = {{android.R.attr.state_checked}, {}};
            sw.setThumbTintList(new ColorStateList(states, new int[]{colors.primary, colors.onSurfaceMuted}));
            sw.setTrackTintList(new ColorStateList(states, new int[]{
                    UiKit.Colors.applyAlpha(colors.primary, 0x66), colors.surfaceHighest}));
            sw.setChecked(item.selected);
            sw.setOnCheckedChangeListener((b, checked) -> {
                item.setSelected(checked);
                updateApplyButton();
            });
            top.addView(sw);
        }
        card.addView(top);

        if (!item.reason.isEmpty()) {
            TextView reasonTv = new TextView(activity);
            reasonTv.setText(item.reason);
            reasonTv.setTextColor(colors.onSurfaceVariant);
            reasonTv.setTextSize(11.5f);
            reasonTv.setPadding(0, dp(4), 0, 0);
            card.addView(reasonTv);
        }
        return card;
    }

    private void confirmApply() {
        List<String> selected = TvBloatScanner.selectedPackages(currentItems, scannedProfile);
        if (selected.isEmpty()) return;
        new AlertDialog.Builder(activity, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle("Disable " + selected.size() + " package" + (selected.size() == 1 ? "" : "s") + "?")
                .setMessage("Uses reversible pm disable-user --user 0 and merges into your Undo rollback snapshot.")
                .setNegativeButton("Cancel", null)
                .setPositiveButton("Disable", (d, w) -> executeApply())
                .show();
    }

    private void executeApply() {
        applyBtn.setEnabled(false);
        applyBtn.setAlpha(0.5f);
        applyBtn.setText("Applying…");
        worker.execute(() -> {
            TvBloatScanner.ApplyResult res = TvBloatScanner.applyOverAdb(
                    activity, prefs, tvHost, tvPort, currentItems, scannedProfile);
            main.post(() -> {
                if (closed || !dialog.isShowing()) return;
                if (res.error != null && !res.error.isEmpty() && res.disabledPackages.isEmpty()) {
                    Toast.makeText(activity, "Failed: " + res.error, Toast.LENGTH_LONG).show();
                    updateApplyButton();
                    return;
                }
                Toast.makeText(activity,
                        "Disabled " + res.disabledPackages.size() + " app(s)"
                                + (res.failedPackages.isEmpty() ? " (Undo updated)" : ", " + res.failedPackages.size() + " failed"),
                        Toast.LENGTH_LONG).show();
                if (onApplied != null) onApplied.run();
                dialog.dismiss();
            });
        });
    }

    private void updateApplyButton() {
        int n = TvBloatScanner.selectedPackages(currentItems, scannedProfile).size();
        applyBtn.setText("Disable Selected (" + n + ")");
        applyBtn.setEnabled(n > 0);
        applyBtn.setAlpha(n > 0 ? 1f : 0.45f);
    }

    private int countCategory(TvBloatScanner.Category c) {
        int n = 0;
        for (TvBloatScanner.ScanItem i : currentItems) {
            if (i.category == c) n++;
        }
        return n;
    }

    private static String headerFor(TvBloatScanner.Category c) {
        switch (c) {
            case SAFE_TO_DISABLE: return "SAFE TO DISABLE (OFF BY DEFAULT)";
            case CAUTION: return "CAUTION — REVIEW FIRST";
            case KEEP: return "KEEP";
            case LOCKED: default: return "PROTECTED SYSTEM PACKAGES (LOCKED)";
        }
    }

    private TextView chip(String text, int bg, int fg) {
        TextView tv = new TextView(activity);
        tv.setText(text);
        tv.setTextColor(fg);
        tv.setTextSize(10.5f);
        tv.setTypeface(UiKit.sansBold());
        tv.setBackground(UiKit.shape(activity, bg, 99));
        tv.setPadding(dp(8), dp(4), dp(8), dp(4));
        return tv;
    }

    private TextView pill(String text, int bg, int fg) {
        TextView tv = new TextView(activity);
        tv.setText(text);
        tv.setTextColor(fg);
        tv.setTextSize(13f);
        tv.setTypeface(UiKit.sansBold());
        tv.setGravity(Gravity.CENTER);
        tv.setBackground(UiKit.ripple(activity, bg, 99, 0x22FFFFFF));
        return tv;
    }

    private int dp(float v) {
        return Math.round(v * activity.getResources().getDisplayMetrics().density);
    }
}
