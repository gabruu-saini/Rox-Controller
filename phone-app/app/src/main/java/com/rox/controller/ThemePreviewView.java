package com.rox.controller;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.LinearGradient;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.drawable.Drawable;
import android.view.View;

/**
 * Miniature launcher and remote, drawn in a shared 320 × 144 coordinate space.
 * This is illustrative only: no TV, artwork, or connection data is read.
 */
final class ThemePreviewView extends View {
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF rect = new RectF();
    private final Path path = new Path();
    private final Path rim = new Path();
    private final Matrix transform = new Matrix();
    private final LinearGradient glint = new LinearGradient(0, 0, 1, 1,
            new int[]{Color.WHITE, 0xB3FFFFFF, 0x12FFFFFF, 0x55FFFFFF, 0xDDFFFFFF},
            new float[]{0, .2f, .48f, .82f, 1}, Shader.TileMode.CLAMP);
    private Drawable tvMesh, phoneMesh, currentMesh;
    private int screenX, screenY;
    private boolean liquid;
    private UiKit.Colors colors;

    ThemePreviewView(Context context, UiKit.Colors colors) {
        super(context);
        setColors(colors);
    }

    void setColors(UiKit.Colors palette) {
        colors = palette;
        liquid = colors.glass && colors.finish == GlassFinish.LIQUID;
        tvMesh = colors.glass ? RoxTheme.backdrop(colors) : null;
        phoneMesh = colors.glass ? RoxTheme.backdrop(colors) : null;
        currentMesh = null;
        setContentDescription("TV and remote preview, "
                + (colors.glass ? "iOS Glass" : "Material 3")
                + (colors.glass ? (liquid ? ", Liquid" : ", Frosted") : "")
                + (colors.dark ? ", dark" : ", light"));
        invalidate();
    }

    @Override protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        float scale = Math.min(getWidth() / 320f, getHeight() / 144f);
        if (scale <= 0) return;
        canvas.save();
        canvas.translate((getWidth() - 320 * scale) / 2, (getHeight() - 144 * scale) / 2);
        canvas.scale(scale, scale);
        drawTv(canvas);
        drawRemote(canvas);
        canvas.restore();
    }

    private void drawTv(Canvas canvas) {
        // Display frame, stand and screen.
        box(canvas, 96, 118, 136, 132, 3, colors.onSurfaceVariant);
        box(canvas, 73, 130, 159, 134, 2, colors.onSurface);
        box(canvas, 14, 9, 218, 123, 9, colors.onSurface);
        screen(canvas, 18, 13, 214, 119, 6, tvMesh);
        paint.setColor(colors.onSurface);
        paint.setTypeface(UiKit.sansBold());
        paint.setTextSize(12);
        canvas.drawText("Rox", 28, 31, paint);
        box(canvas, 165, 24, 188, 28, 2, colors.onSurfaceVariant);
        dot(canvas, 199, 26, 5, colors.primary);

        // Hero artwork: a sun over two silhouetted ridges.
        tile(canvas, 28, 38, 204, 80, 7, colors.primaryContainer);
        dot(canvas, 161, 54, 9, colors.primary);
        path.rewind();
        path.moveTo(90, 80);
        path.lineTo(129, 47);
        path.lineTo(154, 70);
        path.lineTo(175, 57);
        path.lineTo(198, 80);
        path.close();
        int heroInk = colors.glass ? colors.onSurface : colors.onPrimaryContainer;
        paint.setColor(UiKit.Colors.applyAlpha(heroInk, 0x80));
        canvas.drawPath(path, paint);
        box(canvas, 37, 47, 85, 52, 2, heroInk);
        box(canvas, 37, 60, 67, 73, 7, colors.primary);
        triangle(canvas, 52, 66.5f, 3.5f, colors.onPrimary);

        for (int i = 0; i < 4; i++) {
            float x = 28 + 45 * i;
            tile(canvas, x, 87, x + 41, 109, colors.glass ? 8 : 5,
                    i == 0 ? colors.primary : colors.surfaceHigh);
            if (i == 0) triangle(canvas, x + 20, 98, 5, colors.onPrimary);
            else {
                int tint = i == 2 ? colors.primary : colors.onSurfaceVariant;
                box(canvas, x + 13, 93, x + 28, 103, i == 1 ? 2 : 5, tint);
                dot(canvas, x + 20.5f, 98, 2.3f, colors.surfaceHigh);
            }
        }
    }

    private void drawRemote(Canvas canvas) {
        box(canvas, 232, 4, 306, 140, 14, colors.onSurface);
        screen(canvas, 235, 7, 303, 137, 11, phoneMesh);
        box(canvas, 260, 10, 278, 13, 2, colors.onSurface);
        box(canvas, 242, 19, 268, 23, 2, colors.onSurface);
        dot(canvas, 292, 21, 3.5f, colors.error);

        tile(canvas, 241, 29, 297, 46, 5, colors.surfaceContainer);
        dot(canvas, 250, 37.5f, 6, colors.primary);
        triangle(canvas, 250, 37.5f, 3, colors.onPrimary);
        box(canvas, 260, 34, 289, 37, 2, colors.onSurface);
        box(canvas, 260, 39, 281, 41, 1, colors.onSurfaceVariant);

        tile(canvas, 246, 50, 292, 96, 23, colors.surfaceHigh);
        dot(canvas, 269, 73, 10, colors.primary);
        for (int i = 0; i < 4; i++) {
            canvas.save();
            canvas.rotate(90 * i, 269, 73);
            triangle(canvas, 285, 73, 3, colors.onSurfaceVariant);
            canvas.restore();
        }
        box(canvas, 244, 102, 294, 106, 2, colors.surfaceHighest);
        box(canvas, 244, 102, 274, 106, 2, colors.primary);
        dot(canvas, 274, 104, 3.5f, colors.primary);
        if (colors.glass) tile(canvas, 239, 113, 299, 132, 10, colors.surfaceHigh);
        else box(canvas, 235, 112, 303, 131, 1, colors.surfaceContainer);
        tile(canvas, 241, 117, 256, 127, 5, colors.primaryContainer);
        for (int i = 0; i < 4; i++) {
            dot(canvas, 248.5f + 14 * i, 122, 2.7f,
                    i == 0 ? (colors.glass ? colors.onSurface : colors.onPrimaryContainer) : colors.onSurfaceVariant);
        }
    }

    private void screen(Canvas canvas, int l, int t, int r, int b, float radius, Drawable mesh) {
        if (mesh == null) {
            box(canvas, l, t, r, b, radius, colors.surface);
            return;
        }
        currentMesh = mesh;
        screenX = l;
        screenY = t;
        mesh.setBounds(0, 0, r - l, b - t);
        canvas.save();
        path.rewind();
        path.addRoundRect(l, t, r, b, radius, radius, Path.Direction.CW);
        canvas.clipPath(path);
        canvas.translate(l, t);
        mesh.draw(canvas);
        canvas.restore();
    }

    private void tile(Canvas canvas, float l, float t, float r, float b, float radius, int fill) {
        if (!colors.glass) {
            box(canvas, l, t, r, b, radius, fill);
            return;
        }
        boolean accent = fill == colors.primary;
        int tint = accent ? fill : UiKit.Colors.applyAlpha(fill, liquid ? 64 : 180);
        box(canvas, l, t, r, b, radius, tint);
        if (liquid && !accent) {
            // Re-sample the same miniature wallpaper at higher magnification only inside
            // the rim. All glyphs are drawn afterwards, outside this clipped transform.
            float inset = Math.min(2.5f, radius * .4f);
            rim.rewind();
            rim.addRoundRect(l, t, r, b, radius, radius, Path.Direction.CW);
            rim.addRoundRect(l + inset, t + inset, r - inset, b - inset, radius - inset,
                    radius - inset, Path.Direction.CCW);
            canvas.save();
            canvas.clipPath(rim);
            canvas.scale(1.35f, 1.35f, (l + r) / 2, (t + b) / 2);
            canvas.translate(screenX, screenY);
            currentMesh.draw(canvas);
            canvas.restore();
        }
        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeWidth(liquid ? 1.35f : .75f);
        if (liquid) {
            transform.setScale(r - l, b - t);
            transform.postTranslate(l, t);
            glint.setLocalMatrix(transform);
            paint.setShader(glint);
        }
        box(canvas, l, t, r, b, radius, liquid ? Color.WHITE : colors.edge);
        paint.setShader(null);
        paint.setStyle(Paint.Style.FILL);
    }

    private void box(Canvas canvas, float l, float t, float r, float b, float radius, int fill) {
        rect.set(l, t, r, b);
        paint.setColor(fill);
        canvas.drawRoundRect(rect, radius, radius, paint);
    }

    private void dot(Canvas canvas, float x, float y, float radius, int fill) {
        paint.setColor(fill);
        canvas.drawCircle(x, y, radius, paint);
    }

    private void triangle(Canvas canvas, float x, float y, float size, int fill) {
        path.rewind();
        path.moveTo(x - size * 0.6f, y - size);
        path.lineTo(x + size, y);
        path.lineTo(x - size * 0.6f, y + size);
        path.close();
        paint.setColor(fill);
        canvas.drawPath(path, paint);
    }
}
