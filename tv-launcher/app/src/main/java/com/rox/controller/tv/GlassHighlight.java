package com.rox.controller.tv;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.drawable.Drawable;
import android.view.View;

/** One moving focus target underneath every zone; its interior never covers banner art. */
final class GlassHighlight extends View {
    private final Paint ring = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint keyline = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF rect = new RectF();
    private final Drawable lens;
    private float radius;
    private boolean tile, moving;

    GlassHighlight(Context c, TvTheme theme) {
        super(c);
        ring.setStyle(Paint.Style.STROKE);
        ring.setStrokeWidth(Ui.dp(c, 3.5f));
        ring.setColor(theme.focus);
        keyline.setStyle(Paint.Style.STROKE);
        keyline.setStrokeWidth(Ui.dp(c, 5.5f));
        keyline.setColor(theme.dark ? 0xBD051023 : 0xE6FFFFFF);
        lens = theme.glass ? theme.panel(c, 16) : null;
        if (lens != null) lens.setCallback(this);
    }

    @Override protected boolean verifyDrawable(Drawable who) {
        return who == lens || super.verifyDrawable(who);
    }

    void set(RectF r, float radius) {
        rect.set(r);
        this.radius = radius;
        invalidate();
    }

    // Do not allocate a new effect for every intermediate shape during D-pad motion.
    void setMoving(boolean moving) {
        this.moving = moving;
        invalidate();
    }

    void setLift(boolean tile) {
        this.tile = tile;
        invalidate();
    }

    @Override protected void onDraw(Canvas canvas) {
        if (rect.isEmpty()) return;
        if (tile && !moving && lens != null) {
            lens.setBounds(Math.round(rect.left), Math.round(rect.top), Math.round(rect.right), Math.round(rect.bottom));
            lens.draw(canvas);
        }
        float h = ring.getStrokeWidth() / 2;
        canvas.drawRoundRect(rect.left+h, rect.top+h, rect.right-h, rect.bottom-h, radius, radius, keyline);
        canvas.drawRoundRect(rect.left+h, rect.top+h, rect.right-h, rect.bottom-h, radius, radius, ring);
    }
}
