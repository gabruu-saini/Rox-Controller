package com.rox.controller.tv;

import android.content.Context;
import android.content.Intent;
import android.media.tv.TvContract;
import android.media.tv.TvInputInfo;
import android.media.tv.TvInputManager;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/** Compact glass dropdown listing HDMI ports, AV and Live TV; switches via the TV input framework. */
final class InputsMenu {

    static final class Item {
        String label;
        boolean connected;
        Intent intent;
    }

    final FrameLayout panel;
    private final LinearLayout list;
    private final Context c;
    private final List<Item> items = new ArrayList<>();
    private final List<TextView> rows = new ArrayList<>();
    private int sel;
    private boolean open;
    private final TvTheme theme;

    InputsMenu(Context c) {
        this.c = c;
        theme = TvTheme.of(c);
        panel = new FrameLayout(c);
        panel.setBackground(theme.panel(c, 16));
        panel.setPadding(Ui.dp(c, 6), Ui.dp(c, 6), Ui.dp(c, 6), Ui.dp(c, 6));
        panel.setElevation(Ui.dp(c, 12));
        panel.setVisibility(View.GONE);
        list = new LinearLayout(c);
        list.setOrientation(LinearLayout.VERTICAL);
        panel.addView(list);
    }

    boolean isOpen() {
        return open;
    }

    void open(int leftPx, int topPx) {
        open = true;
        panel.animate().cancel();
        load();
        list.removeAllViews();
        rows.clear();
        List<View[]> focusRows = new ArrayList<>();
        if (items.isEmpty()) {
            TextView empty = Ui.text(c, 500, 15, theme.ink);
            empty.setText("No inputs · Close");
            empty.setGravity(Gravity.CENTER_VERTICAL);
            empty.setPadding(Ui.dp(c, 14), 0, Ui.dp(c, 14), 0);
            empty.setOnClickListener(v -> close());
            list.addView(empty, new LinearLayout.LayoutParams(Ui.dp(c, 200), Ui.dp(c, 42)));
            rows.add(empty);
            focusRows.add(new View[]{empty});
        } else {
            for (Item it : items) {
                TextView t = Ui.text(c, 400, 15, it.connected ? theme.ink : theme.secondary);
                t.setText(it.label);
                t.setGravity(Gravity.CENTER_VERTICAL);
                t.setPadding(Ui.dp(c, 14), 0, Ui.dp(c, 14), 0);
                list.addView(t, new LinearLayout.LayoutParams(Ui.dp(c, 188), Ui.dp(c, 38)));
                rows.add(t);
                focusRows.add(new View[]{t});
            }
        }
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.leftMargin = leftPx;
        lp.topMargin = topPx;
        panel.setLayoutParams(lp);
        sel = 0;
        FocusLinks.bind(focusRows, 0, true);
        paint();
        panel.setVisibility(View.VISIBLE);
        panel.setAlpha(0f);
        panel.setPivotY(0);
        panel.setScaleY(0.94f);
        panel.animate().alpha(1f).scaleY(1f).setDuration(160).start();
    }

    void close() {
        if (!open && panel.getVisibility() == View.GONE) return;
        open = false;
        panel.animate().cancel();
        panel.animate().alpha(0f).setDuration(110).withEndAction(() -> {
            if (!open) panel.setVisibility(View.GONE);
        }).start();
    }

    void move(int d) {
        if (items.isEmpty()) return;
        int[] widths = new int[items.size()];
        java.util.Arrays.fill(widths, 1);
        sel = FocusGraph.neighbor(widths, sel, d < 0 ? FocusGraph.UP : FocusGraph.DOWN);
        paint();
        if (sel >= 0 && sel < rows.size()) FocusLinks.focus(rows.get(sel));
    }

    boolean isEmpty() {
        return items.isEmpty();
    }

    Intent selected() {
        return items.isEmpty() ? null : items.get(sel).intent;
    }

    private void paint() {
        for (int i = 0; i < rows.size(); i++) {
            rows.get(i).setBackground(i == sel ? Ui.rounded(theme.surface, Ui.dp(c, 11), Ui.dp(c, 2), theme.focus) : null);
        }
    }

    private void load() {
        items.clear();
        items.addAll(list(c));
    }

    /** HDMI ports (sorted), then AV, then Live TV; also used by the phone page. */
    static List<Item> list(Context c) {
        List<Item> items = new ArrayList<>();
        TvInputManager tim = (TvInputManager) c.getSystemService(Context.TV_INPUT_SERVICE);
        if (tim == null) return items;
        List<Item> hdmi = new ArrayList<>(), av = new ArrayList<>();
        TvInputInfo tuner = null;
        List<TvInputInfo> tvInputs;
        try {
            tvInputs = tim.getTvInputList();
        } catch (Throwable unavailable) {
            return items;
        }
        for (TvInputInfo info : tvInputs) {
            if (info.isHidden(c)) continue;
            int type = info.getType();
            if (type == TvInputInfo.TYPE_TUNER) {
                if (tuner == null) tuner = info;
                continue;
            }
            if (!info.isPassthroughInput()) continue;
            Item it = new Item();
            CharSequence custom = info.loadCustomLabel(c);
            String label = String.valueOf(custom != null ? custom : info.loadLabel(c));
            if (label.replace(" ", "").equalsIgnoreCase("hdmi3") || info.getId().contains("Hdmi3InputService")) {
                label = "CCTV Viewer (NVR)";
            }
            it.label = label;
            it.connected = tim.getInputState(info.getId()) != TvInputManager.INPUT_STATE_DISCONNECTED;
            it.intent = new Intent(Intent.ACTION_VIEW, TvContract.buildChannelUriForPassthroughInput(info.getId()))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            if (type == TvInputInfo.TYPE_HDMI) hdmi.add(it); else av.add(it);
        }
        Collections.sort(hdmi, (a, b) -> a.label.compareTo(b.label));
        items.addAll(hdmi);
        items.addAll(av);
        Intent live = c.getPackageManager().getLeanbackLaunchIntentForPackage("com.android.tv");
        if (live != null || tuner != null) {
            Item it = new Item();
            it.label = "Live TV";
            it.connected = true;
            it.intent = live != null ? live : new Intent(Intent.ACTION_VIEW,
                    TvContract.buildChannelsUriForInput(tuner.getId()));
            it.intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            items.add(it);
        }
        return items;
    }
}
