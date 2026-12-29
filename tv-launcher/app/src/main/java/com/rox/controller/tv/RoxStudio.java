package com.rox.controller.tv;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RadialGradient;
import android.graphics.RectF;
import android.graphics.Shader;

/**
 * One-pass procedural renderer for Rox Studio (Adaptive). Produces a single opaque RGB_565 bitmap
 * capped at 1280x720 (<= 1.76 MiB). Zero offscreen layers, zero blur passes, zero frame loops.
 */
final class RoxStudio {
    private static final int WINE_SHADOW = 0x59340413; // dark wine @ ~35% opacity

    private RoxStudio() {}

    static Bitmap render(RoxStudioLayout.RenderKey key, float density) {
        int[] sz = RoxStudioLayout.rasterSize(key.displayW, key.displayH);
        int rw = sz[0], rh = sz[1];
        Bitmap bmp = Bitmap.createBitmap(rw, rh, Bitmap.Config.RGB_565);
        Canvas cv = new Canvas(bmp);
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        p.setDither(true);

        RoxStudioLayout.Palette pal = RoxStudioLayout.palette(key.glass, key.liquid, key.dark);

        // 1. Vertical sky -> base backdrop
        p.setShader(new LinearGradient(0, 0, 0, rh, pal.sky, pal.base, Shader.TileMode.CLAMP));
        cv.drawRect(0, 0, rw, rh, p);

        // 2. One restrained radial accent wash at (0.63W, 0.42H), r=0.56W
        int washColor = withAlpha(pal.accentWash, pal.washAlpha);
        p.setAlpha(255);
        p.setShader(new RadialGradient(rw * 0.63f, rh * 0.42f, rw * 0.56f,
                washColor, pal.accentWash & 0x00FFFFFF, Shader.TileMode.CLAMP));
        cv.drawRect(0, 0, rw, rh, p);

        // 3. Subtle finish-specific atmosphere
        if (pal.frostedHighlight) {
            int frostWhite = withAlpha(0xFFFFFFFF, 0.07f);
            p.setAlpha(255);
            p.setShader(new RadialGradient(rw * 0.28f, rh * 0.32f, rw * 0.48f,
                    frostWhite, 0x00FFFFFF, Shader.TileMode.CLAMP));
            cv.drawRect(0, 0, rw, rh, p);
        } else if (pal.liquidRims) {
            drawLiquidRim(cv, p, rw * 0.86f, rh * 0.14f, rw * 0.42f, rh * 0.26f, withAlpha(pal.accentWash, 0.10f));
            drawLiquidRim(cv, p, rw * 0.14f, rh * 0.82f, rw * 0.46f, rh * 0.28f, withAlpha(0xFFFFFFFF, 0.07f));
        }

        // 4. Safe-placed ROX wordmark (320 x 100 units + 3-unit wine shadow)
        RoxStudioLayout.MarkBounds displayMark = RoxStudioLayout.computeMark(
                key.displayW, key.displayH, key.sidePx,
                key.topPx, key.bottomPx, density, key.showHistory);
        RoxStudioLayout.MarkBounds rm = RoxStudioLayout.mapToRaster(
                displayMark, key.displayW, key.displayH, rw, rh);
        if (rm.visible) {
            paintWordmark(cv, p, rm, pal);
        }
        return bmp;
    }

    private static void drawLiquidRim(Canvas cv, Paint p, float cx, float cy, float rx, float ry, int color) {
        cv.save();
        cv.translate(cx, cy);
        cv.scale(1f, ry / Math.max(1f, rx));
        p.setAlpha(255);
        p.setShader(new RadialGradient(0, 0, rx, color, color & 0x00FFFFFF, Shader.TileMode.CLAMP));
        cv.drawCircle(0, 0, rx, p);
        cv.restore();
    }

    private static void paintWordmark(Canvas cv, Paint p, RoxStudioLayout.MarkBounds m, RoxStudioLayout.Palette pal) {
        float cx = m.x + m.width / 2f;
        float cy = m.y + m.height / 2f;

        // Soft radial red pool behind the mark (max 12% dark / 6% light)
        int poolCenter = withAlpha(pal.wordmarkColors[1], pal.redPoolAlpha);
        float poolR = Math.max(m.width * 0.62f, m.height * 1.4f);
        p.setAlpha(255);
        p.setShader(new RadialGradient(cx, cy, poolR, poolCenter, poolCenter & 0x00FFFFFF, Shader.TileMode.CLAMP));
        cv.drawCircle(cx, cy, poolR, p);

        Path mark = buildWordmarkPath();
        cv.save();
        cv.translate(m.x, m.y);
        cv.scale(m.scale, m.scale);

        // Dark wine shadow offset y + 3 units
        p.setShader(null);
        p.setStyle(Paint.Style.FILL);
        p.setColor(WINE_SHADOW);
        cv.save();
        cv.translate(0f, 3f);
        cv.drawPath(mark, p);
        cv.restore();

        // Main vertical face gradient (reset alpha after translucent wine shadow!)
        p.setAlpha(255);
        p.setShader(new LinearGradient(0f, 0f, 0f, RoxStudioLayout.MARK_UNIT_H,
                pal.wordmarkColors, RoxStudioLayout.WORDMARK_STOPS, Shader.TileMode.CLAMP));
        cv.drawPath(mark, p);

        // Clipped 1-unit translucent upper-edge specular highlight
        cv.save();
        cv.clipPath(mark);
        p.setShader(null);
        p.setColor(withAlpha(0xFFFFFFFF, pal.dark ? 0.30f : 0.22f));
        cv.drawRect(0f, 0f, RoxStudioLayout.MARK_UNIT_W, 2.2f, p);
        cv.restore();

        cv.restore();
    }

    private static Path buildWordmarkPath() {
        Path p = new Path();
        p.setFillType(Path.FillType.EVEN_ODD);

        // R at x = 0
        p.moveTo(0, 100);
        p.lineTo(0, 0);
        p.lineTo(55, 0);
        p.quadTo(93, 0, 93, 34);
        p.quadTo(93, 56, 71, 65);
        p.lineTo(99, 100);
        p.lineTo(66, 100);
        p.lineTo(43, 69);
        p.lineTo(27, 69);
        p.lineTo(27, 100);
        p.close();
        // R counter
        p.moveTo(27, 22);
        p.lineTo(51, 22);
        p.quadTo(66, 22, 66, 35);
        p.quadTo(66, 47, 51, 47);
        p.lineTo(27, 47);
        p.close();

        // O at x = 108 (outer [0,0,104,100], counter [27,23,77,77])
        p.addOval(new RectF(108, 0, 212, 100), Path.Direction.CW);
        p.addOval(new RectF(135, 23, 185, 77), Path.Direction.CW);

        // X at x = 220
        p.moveTo(220, 0);
        p.lineTo(252, 0);
        p.lineTo(270, 29);
        p.lineTo(288, 0);
        p.lineTo(320, 0);
        p.lineTo(287, 49);
        p.lineTo(320, 100);
        p.lineTo(288, 100);
        p.lineTo(270, 70);
        p.lineTo(252, 100);
        p.lineTo(220, 100);
        p.lineTo(253, 49);
        p.close();

        return p;
    }

    private static int withAlpha(int argb, float alpha) {
        int a = Math.max(0, Math.min(255, Math.round(alpha * 255f)));
        return (a << 24) | (argb & 0x00FFFFFF);
    }
}
