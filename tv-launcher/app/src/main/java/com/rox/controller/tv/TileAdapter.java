package com.rox.controller.tv;

import android.content.Context;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.animation.DecelerateInterpolator;
import android.widget.ImageView;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.List;

/**
 * Fixed banner cells. HomeActivity moves the whole grid and draws its own focus ring;
 * no child scroll container, platform focus search, or per-tile layout wrappers are needed.
 */
final class TileAdapter extends ViewGroup {
    static final float FOCUS_SCALE = 1.09f;
    private static final DecelerateInterpolator EASE = new DecelerateInterpolator(1.6f);

    final List<AppRepo.App> apps = new ArrayList<>();
    private final int columns, cellW, cardW, cardH, rowH, labelGap;
    private final int surface, radius, lift;
    private final TextView caption;
    private int focused = -1;
    private int first;

    TileAdapter(Context ctx, int columns, int cellW, int cardW, int cardH, int labelSpace,
                boolean labels, TvTheme theme) {
        super(ctx);
        this.columns = columns;
        this.cellW = cellW;
        this.cardW = cardW;
        this.cardH = cardH;
        rowH = cardH + labelSpace;
        radius = Ui.dp(ctx, 10);
        lift = Ui.dp(ctx, 4);
        surface = theme.surface;
        labelGap = Ui.dp(ctx, 12);
        setClipChildren(false);
        setFocusable(false);
        setDescendantFocusability(FOCUS_BLOCK_DESCENDANTS);
        // The grid shows one caption; the dock has a separate title above the row.
        if (labels) {
            caption = Ui.text(ctx, 500, 14, theme.ink);
            caption.setGravity(Gravity.CENTER);
            caption.setEllipsize(TextUtils.TruncateAt.END);
            caption.setBackground(Ui.rounded(surface | 0xFF000000, radius, 0, 0));
            caption.setPadding(radius, 0, radius, 0);
            caption.setAlpha(0f);
            addView(caption, cardW, labelSpace - labelGap);
        } else {
            caption = null;
        }
    }

    void setApps(List<AppRepo.App> list) {
        int oldCount = apps.size();
        apps.clear();
        apps.addAll(list);
        if (focused >= apps.size()) focused = -1;
        first = Math.min(first, Math.max(0, apps.size() - columns));
        if (oldCount > apps.size()) removeViews(apps.size(), oldCount - apps.size());
        for (int i = 0; i < apps.size(); i++) {
            ImageView card;
            if (i < oldCount) {
                card = (ImageView) getChildAt(i);
                card.animate().cancel();
            } else {
                card = new ImageView(getContext());
                card.setScaleType(ImageView.ScaleType.CENTER_CROP);
                card.setBackground(Ui.rounded(surface, radius, 0, 0));
                card.setClipToOutline(true);
                card.setForeground(Ui.rounded(0, radius, Ui.dp(getContext(), 1), 0x26FFFFFF));
                addView(card, i, new LayoutParams(cardW, cardH));
            }
            AppRepo.App app = apps.get(i);
            card.setContentDescription(app.label);
            card.setImageBitmap(app.banner);
            float scale = i == focused ? FOCUS_SCALE : 1f;
            card.setScaleX(scale);
            card.setScaleY(scale);
            card.setTranslationZ(i == focused ? lift : 0);
        }
        updateCaption();
        requestLayout();
    }

    int getItemCount() { return apps.size(); }

    View cardAt(int pos) {
        return pos >= 0 && pos < apps.size() ? getChildAt(pos) : null;
    }

    @Override protected void onMeasure(int widthSpec, int heightSpec) {
        int rows = caption == null ? 1 : Math.max(1, (apps.size() + columns - 1) / columns);
        setMeasuredDimension(resolveSize(columns * cellW, widthSpec), resolveSize(rows * rowH, heightSpec));
        measureChildren(widthSpec, heightSpec);
    }

    @Override protected void onLayout(boolean changed, int l, int t, int r, int b) {
        layoutCards();
        if (caption != null) caption.layout(0, 0, cardW, caption.getMeasuredHeight());
    }

    private void layoutCards() {
        for (int i = 0; i < apps.size(); i++) {
            View card = getChildAt(i);
            int x = (caption == null ? i - first : i % columns) * cellW + (cellW - cardW) / 2;
            int y = caption == null ? 0 : (i / columns) * rowH;
            card.setVisibility(caption == null && (i < first || i >= first + columns) ? INVISIBLE : VISIBLE);
            card.layout(x, y, x + cardW, y + cardH);
        }
    }

    void setFocused(int pos) {
        if (pos == focused) return;
        animateCard(focused, false);
        focused = pos;
        // The configured dock can contain more apps than visible slots. Keep the focused
        // tile in the window and sync its geometry before HomeActivity computes the ring.
        if (caption == null && pos >= 0 && (pos < first || pos >= first + columns)) {
            first = pos < first ? pos : pos - columns + 1;
            layoutCards();
        }
        animateCard(pos, true);
        updateCaption();
    }

    private void updateCaption() {
        if (caption == null) return;
        if (focused < 0 || focused >= apps.size()) {
            caption.setAlpha(0f);
            return;
        }
        caption.setText(apps.get(focused).label);
        caption.setTranslationX((focused % columns) * cellW + (cellW - cardW) / 2);
        caption.setTranslationY((focused / columns) * rowH + cardH + labelGap);
        caption.setAlpha(1f);
    }

    private void animateCard(int pos, boolean on) {
        View card = cardAt(pos);
        if (card == null) return;
        float scale = on ? FOCUS_SCALE : 1f;
        card.animate().scaleX(scale).scaleY(scale).translationZ(on ? lift : 0)
                .setDuration(180).setInterpolator(EASE).start();
    }
}
