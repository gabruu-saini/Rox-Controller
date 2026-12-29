package com.rox.controller;

import android.graphics.Canvas;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.LayerDrawable;
import android.os.Build;
import android.util.Log;
import android.view.View;
import android.view.ViewTreeObserver;
import android.widget.AbsListView;
import android.widget.HorizontalScrollView;
import android.widget.ScrollView;

/**
 * A background, never a View effect. The foreground is painted by Android after draw() returns.
 * Replaying the ambient scene rather than the window also keeps user content out of the sample.
 */
final class GlassSurface extends GradientDrawable {
    private final RoxTheme theme;
    private final int tint;
    private final float top, bottom, density;
    private final Paint rim = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path outline = new Path();
    private GlassRenderTier tier;
    private GlassOptics optics;
    private boolean pressed;
    private boolean resizing;

    void setResizing(boolean resizing) {
        this.resizing = resizing;
    }

    GlassSurface(RoxTheme theme, int tint, float top, float bottom, float density) {
        this.theme = theme;
        this.tint = tint;
        this.top = top;
        this.bottom = bottom;
        this.density = density;
        tier = GlassRenderTier.resolve(Build.VERSION.SDK_INT, theme.finish);
        if (theme.finish == GlassFinish.LIQUID) {
            // Low-energy reflection survives even on devices without RenderEffect.
            setOrientation(Orientation.TL_BR);
            setColors(new int[]{theme.highlight(tint), tint, tint});
        } else {
            setColor(tint);
        }
        rim.setStyle(Paint.Style.STROKE);
        rim.setStrokeWidth(density * (theme.finish == GlassFinish.LIQUID ? 1.8f : 1.2f));
        rim.setColor(theme.edge);
    }

    @Override protected void onBoundsChange(Rect b) {
        super.onBoundsChange(b);
        optics = null;
        outline.reset();
        if (b.isEmpty()) return;
        float limit = Math.min(b.width(), b.height()) * .5f;
        float t = Math.min(top, limit), u = Math.min(bottom, limit);
        outline.addRoundRect(new RectF(b), new float[]{t,t,t,t,u,u,u,u}, Path.Direction.CW);
        if (theme.finish == GlassFinish.LIQUID) {
            rim.setShader(new LinearGradient(b.left, b.top, b.right, b.bottom,
                    new int[]{0xFAFFFFFF, 0x80FFFFFF, 0x18FFFFFF, 0x38FFFFFF, 0xACFFFFFF},
                    new float[]{0, .17f, .47f, .72f, 1}, Shader.TileMode.CLAMP));
        }
    }

    @Override public boolean isStateful() { return true; }

    @Override protected boolean onStateChange(int[] state) {
        boolean down = false;
        for (int value : state) if (value == android.R.attr.state_pressed) down = true;
        boolean changed = down != pressed;
        pressed = down;
        return super.onStateChange(state) || changed;
    }

    @Override public void draw(Canvas canvas) {
        Rect b = getBounds();
        if (b.isEmpty()) return;
        int save = canvas.save();
        canvas.clipPath(outline);
        if (!resizing && Build.VERSION.SDK_INT >= 31 && canvas.isHardwareAccelerated()
                && tier != GlassRenderTier.LAYERED_FALLBACK && Math.min(b.width(), b.height()) >= density * 20) {
            drawProxy(canvas, b);
        }
        super.draw(canvas);
        if (pressed) canvas.drawColor(0x15FFFFFF);
        canvas.drawPath(outline, rim);
        canvas.restoreToCount(save);
    }

    private void drawProxy(Canvas canvas, Rect b) {
        Drawable.Callback owner = getCallback();
        while (owner instanceof Drawable wrapper) owner = wrapper.getCallback();
        if (!(owner instanceof View host)) return;
        // Use untransformed layout coordinates: an entrance animation must not leave a
        // permanent offset in the cached backdrop once its scale and translation settle.
        int x = host.getLeft() + b.left, y = host.getTop() + b.top;
        int tintBelow = 0;
        for (View v = host.getParent() instanceof View parent ? parent : null;
             v != null; v = v.getParent() instanceof View parent ? parent : null) {
            x -= v.getScrollX();
            y -= v.getScrollY();
            if (v instanceof ScrollView || v instanceof HorizontalScrollView || v instanceof AbsListView) {
                trackScroll(host);
            }
            Drawable background = v.getBackground();
            if (background instanceof LayerDrawable layer && layer.getNumberOfLayers() > 0) {
                background = layer.getDrawable(0);
            }
            if (background instanceof GlassSurface surface) {
                tintBelow = RoxTheme.over(tintBelow, surface.tint);
            }
            if (!(background instanceof AmbientBackdrop scene)) {
                x += v.getLeft();
                y += v.getTop();
                continue;
            }
            if (scene.getBounds().isEmpty()) return;
            int checkpoint = canvas.save();
            try {
                canvas.translate(b.left, b.top);
                if (optics == null) optics = new GlassOptics(tier, b.width(), b.height(), top, bottom, density);
                optics.draw(canvas, scene, x, y, tintBelow);
            } catch (IllegalArgumentException | IllegalStateException unsupported) {
                // A driver rejecting AGSL must not crash setup or silently masquerade as Liquid.
                tier = tier == GlassRenderTier.AGSL_LIQUID
                        ? GlassRenderTier.BLUR_FROSTED : GlassRenderTier.LAYERED_FALLBACK;
                Log.w("RoxGlass", "Backdrop effect rejected; fallback=" + tier, unsupported);
                optics = null;
                invalidateSelf();
            } finally {
                canvas.restoreToCount(checkpoint);
            }
            return;
        }
    }

    // Display lists are reused while scrolling. Resample only on actual movement, never on idle.
    private static void trackScroll(View host) {
        // One listener per host, never retain discarded backgrounds when a selection changes.
        if (host.getTag(R.id.glass_scroll_observer) != null) return;
        ViewTreeObserver.OnScrollChangedListener scroll = host::invalidate;
        host.setTag(R.id.glass_scroll_observer, scroll);
        host.getViewTreeObserver().addOnScrollChangedListener(scroll);
        host.addOnAttachStateChangeListener(new View.OnAttachStateChangeListener() {
            @Override public void onViewAttachedToWindow(View v) {}
            @Override public void onViewDetachedFromWindow(View v) {
                v.getViewTreeObserver().removeOnScrollChangedListener(scroll);
                v.removeOnAttachStateChangeListener(this);
                v.setTag(R.id.glass_scroll_observer, null);
            }
        });
    }
}
