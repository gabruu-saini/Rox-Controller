package com.rox.controller;

import android.graphics.Canvas;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RadialGradient;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.drawable.GradientDrawable;

/**
 * Static scene shared by the window and its glass proxies. Coordinates are fractions of the
 * window, not of each card. Only analytic color fields are replayed; never capture a View.
 */
final class AmbientBackdrop extends GradientDrawable {
    private final RoxTheme theme;
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path clip = new Path();
    private Shader[] layers;

    AmbientBackdrop(RoxTheme theme) {
        this.theme = theme;
        setColor(theme.surface);
    }

    @Override protected void onBoundsChange(Rect bounds) {
        super.onBoundsChange(bounds);
        layers = null;
        clip.reset();
    }

    private void layout(Rect b) {
        int w = b.width(), h = b.height();
        float s = Math.min(w, h);
        int[] tones = theme.orbs;
        layers = new Shader[]{
                new LinearGradient(b.left, b.top, b.right, b.bottom,
                        new int[]{theme.surface, theme.backdropMid, theme.backdropEnd},
                        null, Shader.TileMode.CLAMP),
                orb(b, .94f, .12f, .57f * s, tones[0]),
                orb(b, .04f, .32f, .63f * s, tones[1]),
                orb(b, .91f, .54f, .52f * s, tones[2]),
                orb(b, .18f, .74f, .48f * s, tones[0]),
                orb(b, .82f, .96f, .58f * s, tones[1]),
                orb(b, .06f, .99f, .36f * s, tones[2])
        };
        float[] radii = getCornerRadii();
        if (radii != null) clip.addRoundRect(new RectF(b), radii, Path.Direction.CW);
        else if (getCornerRadius() > 0) {
            clip.addRoundRect(new RectF(b), getCornerRadius(), getCornerRadius(), Path.Direction.CW);
        }
    }

    private static Shader orb(Rect b, float x, float y, float r, int tone) {
        return new RadialGradient(b.left + x * b.width(), b.top + y * b.height(), r,
                new int[]{tone, RoxTheme.applyAlpha(tone, 202), RoxTheme.applyAlpha(tone, 48),
                        RoxTheme.applyAlpha(tone, 0)}, new float[]{0, .35f, .74f, 1}, Shader.TileMode.CLAMP);
    }

    @Override public void draw(Canvas canvas) {
        Rect bounds = getBounds();
        if (bounds.isEmpty()) return;
        if (layers == null) layout(bounds);
        int save = canvas.save();
        if (!clip.isEmpty()) canvas.clipPath(clip);
        for (Shader shader : layers) {
            paint.setShader(shader);
            canvas.drawRect(bounds, paint);
        }
        canvas.restoreToCount(save);
    }
}
