package com.rox.controller.tv;

import android.graphics.Bitmap;
import android.graphics.BitmapShader;
import android.graphics.Canvas;
import android.graphics.ColorFilter;
import android.graphics.LinearGradient;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.drawable.Drawable;
import android.os.Build;
import android.view.View;

/**
 * A backdrop-only drawable. API 28 draws a small prefiltered texture and a cached rim;
 * API 31+ filters a separate RenderNode. Menu labels, clock and app icons never enter it.
 */
final class Frost extends Drawable {
    private final TvTheme theme;
    private final int tint;
    private final float radius, density;
    private final Paint texture = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
    private final Paint wash = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint edge = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF box = new RectF();
    private final Matrix matrix = new Matrix();
    private final Path clip = new Path();
    private final int[] location = new int[2];
    private Bitmap sample;
    private TvOptics optics;
    private boolean rejected;

    Frost(TvTheme theme, float radius, float density, int tint) {
        this.theme = theme;
        this.radius = radius;
        this.density = density;
        this.tint = tint;
        wash.setColor(tint);
        edge.setStyle(Paint.Style.STROKE);
        edge.setStrokeWidth(Math.max(1f, density * (theme.liquid ? 1.35f : .75f)));
        edge.setColor(theme.dark ? 0x58FFFFFF : 0xADFFFFFF);
        if (theme.liquid) {
            edge.setShader(new LinearGradient(0, 0, 1, 1,
                    new int[]{0xFFFFFFFF, 0xAFFFFFFF, 0x18FFFFFF, 0x80FFFFFF},
                    new float[]{0, .16f, .55f, 1}, Shader.TileMode.CLAMP));
        }
    }

    static Bitmap sample(Bitmap photo) {
        if (photo == null) return null;
        boolean nativeBlur = Build.VERSION.SDK_INT >= 31;
        int width = Math.min(photo.getWidth(), nativeBlur ? 480 : 128);
        int height = Math.max(1, Math.round((float) width * photo.getHeight() / photo.getWidth()));
        Bitmap small = Bitmap.createScaledBitmap(photo, width, height, true);
        return nativeBlur ? small : Ui.blur(small, 3, 2);
    }

    void setSource(Bitmap bitmap) {
        if (sample == bitmap) return;
        sample = bitmap;
        texture.setShader(bitmap == null ? null : new BitmapShader(bitmap, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP));
        if (optics != null) optics.clearSource();
        invalidateSelf();
    }

    @Override protected void onBoundsChange(Rect bounds) {
        box.set(bounds);
        clip.rewind();
        clip.addRoundRect(box, radius, radius, Path.Direction.CW);
        if (edge.getShader() != null) {
            matrix.setScale(box.width(), box.height());
            matrix.postTranslate(box.left, box.top);
            edge.getShader().setLocalMatrix(matrix);
        }
    }

    @Override public void draw(Canvas canvas) {
        if (box.isEmpty()) return;
        if (sample != null && getCallback() instanceof View host) {
            host.getLocationInWindow(location);
            View root = host.getRootView();
            float scale = Math.max(root.getWidth() / (float) sample.getWidth(),
                    root.getHeight() / (float) sample.getHeight());
            float x = (root.getWidth() - sample.getWidth() * scale) / 2 - location[0] - box.left;
            float y = (root.getHeight() - sample.getHeight() * scale) / 2 - location[1] - box.top;
            boolean drawn = false;
            if (Build.VERSION.SDK_INT >= 31 && canvas.isHardwareAccelerated() && !rejected) {
                int saved = canvas.save();
                try {
                    canvas.clipPath(clip);
                    canvas.translate(box.left, box.top);
                    if (optics == null) optics = new TvOptics(theme.liquid, density);
                    optics.draw(canvas, sample, getBounds(), radius, scale, x, y);
                    drawn = true;
                } catch (IllegalArgumentException | IllegalStateException unavailable) {
                    android.util.Log.w("RoxTVGlass", "Using layered fallback", unavailable);
                    rejected = true;
                } finally {
                    canvas.restoreToCount(saved);
                }
            }
            if (!drawn) {
                matrix.setScale(scale, scale);
                matrix.postTranslate(x + box.left, y + box.top);
                texture.getShader().setLocalMatrix(matrix);
                canvas.drawRoundRect(box, radius, radius, texture);
            }
        }
        canvas.drawRoundRect(box, radius, radius, wash);
        canvas.drawRoundRect(box, radius, radius, edge);
    }

    @Override public void setAlpha(int alpha) { wash.setAlpha(alpha * (tint >>> 24) / 255); invalidateSelf(); }
    @Override public void setColorFilter(ColorFilter filter) { wash.setColorFilter(filter); invalidateSelf(); }
    @Override public int getOpacity() { return PixelFormat.TRANSLUCENT; }
}
