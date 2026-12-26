package com.rox.controller;

import android.app.Activity;
import android.app.Dialog;
import android.graphics.drawable.ColorDrawable;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.util.List;

/**
 * Focused bottom-sheet dialog displaying memorized offline voice shortcuts with
 * single-item delete and confirmation-gated Clear All.
 */
final class LearnedPlaybooksDialog {
    static void show(Activity activity, UiKit.Colors colors, LearnedPlaybookStore store, Runnable onChanged) {
        if (activity == null || activity.isFinishing() || activity.isDestroyed() || store == null) return;

        Dialog d = new Dialog(activity, RoxTheme.fullscreenTheme(activity));
        d.requestWindowFeature(Window.FEATURE_NO_TITLE);
        Window w = d.getWindow();
        if (w != null) {
            w.setBackgroundDrawable(new ColorDrawable(android.graphics.Color.TRANSPARENT));
            w.setDimAmount(0.48f);
            w.addFlags(android.view.WindowManager.LayoutParams.FLAG_DIM_BEHIND);
            RoxTheme.applyBars(w, colors);
            w.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT);
        }

        LinearLayout outer = new LinearLayout(activity);
        outer.setOrientation(LinearLayout.VERTICAL);
        outer.setGravity(Gravity.BOTTOM);
        outer.setOnClickListener(v -> d.dismiss());

        LinearLayout sheet = new LinearLayout(activity);
        sheet.setOrientation(LinearLayout.VERTICAL);
        sheet.setBackground(UiKit.shapeRadii(activity, colors.surfaceLow, 28, 0));
        sheet.setPadding(UiKit.dp(activity, 20), UiKit.dp(activity, 18),
                UiKit.dp(activity, 20), UiKit.dp(activity, 26));
        sheet.setOnClickListener(v -> {
            // consume clicks inside sheet
        });

        LinearLayout header = new LinearLayout(activity);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);

        TextView title = new TextView(activity);
        title.setText("Learned Voice Shortcuts");
        title.setTextColor(colors.onSurface);
        title.setTextSize(18);
        title.setTypeface(UiKit.sansBold());
        header.addView(title, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView countBadge = new TextView(activity);
        countBadge.setTextColor(colors.onSecondaryContainer);
        countBadge.setTextSize(12);
        countBadge.setTypeface(UiKit.sansMedium());
        countBadge.setBackground(UiKit.shape(activity, colors.secondaryContainer, 99));
        countBadge.setPadding(UiKit.dp(activity, 10), UiKit.dp(activity, 4),
                UiKit.dp(activity, 10), UiKit.dp(activity, 4));
        header.addView(countBadge);

        TextView clearBtn = new TextView(activity);
        clearBtn.setText("Clear All");
        clearBtn.setMinHeight(UiKit.dp(activity, 48));
        clearBtn.setGravity(Gravity.CENTER);
        clearBtn.setTextColor(colors.error);
        clearBtn.setTextSize(12.5f);
        clearBtn.setTypeface(UiKit.sansMedium());
        clearBtn.setBackground(UiKit.ripple(activity, colors.errorContainer, 99, colors.ripple));
        clearBtn.setPadding(UiKit.dp(activity, 12), UiKit.dp(activity, 6),
                UiKit.dp(activity, 12), UiKit.dp(activity, 6));
        LinearLayout.LayoutParams clrLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        clrLp.leftMargin = UiKit.dp(activity, 8);
        header.addView(clearBtn, clrLp);

        TextView closeBtn = new TextView(activity);
        closeBtn.setText("✕");
        closeBtn.setContentDescription("Close");
        closeBtn.setTextColor(colors.onSurfaceVariant);
        closeBtn.setTextSize(16);
        closeBtn.setGravity(Gravity.CENTER);
        closeBtn.setBackground(UiKit.ripple(activity, colors.surfaceHigh, 99, colors.ripple));
        LinearLayout.LayoutParams xLp = new LinearLayout.LayoutParams(
                UiKit.dp(activity, 48), UiKit.dp(activity, 48));
        xLp.leftMargin = UiKit.dp(activity, 8);
        closeBtn.setOnClickListener(v -> d.dismiss());
        header.addView(closeBtn, xLp);

        sheet.addView(header);

        TextView sub = new TextView(activity);
        sub.setText("Stored locally on this phone only — zero cloud sync, zero secrets.");
        sub.setTextColor(colors.onSurfaceMuted);
        sub.setTextSize(12);
        sub.setPadding(0, UiKit.dp(activity, 6), 0, UiKit.dp(activity, 12));
        sheet.addView(sub);

        ScrollView sv = new ScrollView(activity);
        LinearLayout listBox = new LinearLayout(activity);
        listBox.setOrientation(LinearLayout.VERTICAL);
        sv.addView(listBox);
        int maxH = Math.round(activity.getResources().getDisplayMetrics().heightPixels * 0.56f);
        sheet.addView(sv, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT));
        sv.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) -> {
            if (b - t > maxH) {
                ViewGroup.LayoutParams lp = sv.getLayoutParams();
                lp.height = maxH;
                sv.setLayoutParams(lp);
            }
        });

        final Runnable[] renderRef = new Runnable[1];
        renderRef[0] = () -> {
            listBox.removeAllViews();
            List<LearnedPlaybookStore.Entry> entries = store.listEntries();
            countBadge.setText(String.valueOf(entries.size()));
            clearBtn.setEnabled(!entries.isEmpty());
            clearBtn.setAlpha(entries.isEmpty() ? 0.4f : 1f);

            if (entries.isEmpty()) {
                TextView empty = new TextView(activity);
                empty.setText("No learned shortcuts yet.\n\nVoice commands auto-learn for instant offline replay after 3 verified uses of the same action.");
                empty.setTextColor(colors.onSurfaceVariant);
                empty.setTextSize(13.5f);
                empty.setGravity(Gravity.CENTER);
                empty.setBackground(UiKit.shape(activity, colors.surfaceContainer, 18));
                empty.setPadding(UiKit.dp(activity, 18), UiKit.dp(activity, 24),
                        UiKit.dp(activity, 18), UiKit.dp(activity, 24));
                listBox.addView(empty);
                return;
            }

            for (LearnedPlaybookStore.Entry entry : entries) {
                LinearLayout row = new LinearLayout(activity);
                row.setOrientation(LinearLayout.HORIZONTAL);
                row.setGravity(Gravity.CENTER_VERTICAL);
                row.setBackground(UiKit.shape(activity, colors.surfaceContainer, 18));
                row.setPadding(UiKit.dp(activity, 14), UiKit.dp(activity, 12),
                        UiKit.dp(activity, 10), UiKit.dp(activity, 12));

                LinearLayout txt = new LinearLayout(activity);
                txt.setOrientation(LinearLayout.VERTICAL);

                TextView phrase = new TextView(activity);
                phrase.setText("\"" + entry.display + "\"");
                phrase.setTextColor(colors.onSurface);
                phrase.setTextSize(14);
                phrase.setTypeface(UiKit.sansMedium());
                txt.addView(phrase);

                TextView action = new TextView(activity);
                action.setText("⚡ " + entry.actionSummary());
                action.setTextColor(colors.primary);
                action.setTextSize(12.5f);
                action.setPadding(0, UiKit.dp(activity, 2), 0, 0);
                txt.addView(action);

                TextView meta = new TextView(activity);
                meta.setText(entry.hitCount + " hits · " + entry.lang);
                meta.setTextColor(colors.onSurfaceMuted);
                meta.setTextSize(11.5f);
                meta.setPadding(0, UiKit.dp(activity, 2), 0, 0);
                txt.addView(meta);

                row.addView(txt, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

                TextView del = new TextView(activity);
                del.setText("Delete");
                del.setMinHeight(UiKit.dp(activity, 48));
                del.setGravity(Gravity.CENTER);
                del.setTextColor(colors.error);
                del.setTextSize(12);
                del.setTypeface(UiKit.sansMedium());
                del.setBackground(UiKit.ripple(activity, colors.surfaceHigh, 99, colors.ripple));
                del.setPadding(UiKit.dp(activity, 10), UiKit.dp(activity, 6),
                        UiKit.dp(activity, 10), UiKit.dp(activity, 6));
                del.setOnClickListener(v -> {
                    store.deleteEntry(entry.key);
                    renderRef[0].run();
                    if (onChanged != null) onChanged.run();
                });
                row.addView(del);

                LinearLayout.LayoutParams rLp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                rLp.bottomMargin = UiKit.dp(activity, 8);
                listBox.addView(row, rLp);
            }
        };

        clearBtn.setOnClickListener(v -> RoxTheme.alert(activity)
                .setTitle("Clear all learned shortcuts?")
                .setMessage("Removes every memorized offline voice shortcut from this phone.")
                .setNegativeButton("Cancel", null)
                .setPositiveButton("Clear All", (dlg, which) -> {
                    store.clearAll();
                    renderRef[0].run();
                    if (onChanged != null) onChanged.run();
                })
                .show());

        renderRef[0].run();
        outer.addView(sheet, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        d.setContentView(outer);
        UiKit.jellyEnter(sheet, 0, 28f);
        d.show();
    }

    private LearnedPlaybooksDialog() {}
}
