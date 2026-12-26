package com.rox.controller.tv;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RadialGradient;
import android.graphics.Shader;

import java.util.Random;

/** A single, bounded raster per slide. Nothing is redrawn between transitions. */
final class StockScenes {
    private final Paint brush = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path path = new Path();
    private final Random random = new Random(902);
    private final Canvas canvas;
    private final boolean dark;

    static Bitmap render(WallpaperPlaylist.Scene scene, boolean dark) {
        Bitmap bitmap = Bitmap.createBitmap(1280, 720, Bitmap.Config.RGB_565);
        new StockScenes(new Canvas(bitmap), dark).paint(scene);
        return bitmap;
    }

    private StockScenes(Canvas canvas, boolean dark) {
        this.canvas = canvas;
        this.dark = dark;
        brush.setDither(true);
    }

    private void paint(WallpaperPlaylist.Scene scene) {
        boolean desert = scene == WallpaperPlaylist.Scene.DUNES;
        boolean sea = scene == WallpaperPlaylist.Scene.COAST;
        int sky = desert ? (dark ? 0xFF352244 : 0xFFEAA78C)
                : sea ? (dark ? 0xFF083453 : 0xFF89C9DA) : (dark ? 0xFF101E4E : 0xFF88BEEC);
        int middle = desert ? 0xFFD26654 : sea ? 0xFF62BEB7 : (dark ? 0xFF6368B2 : 0xFFDBD1F3);
        int horizon = desert ? 0xFFFFCF83 : sea ? 0xFFFFE2B1 : 0xFFFFB789;
        gradient(0, 424, sky, middle, horizon);
        canvas.drawRect(0, 0, 1280, 720, brush);
        int lightX = sea ? 766 : 868;
        int lightY = desert ? 275 : 218;
        if (dark) {
            color(0x85FFFFFF);
            for (int i = 0; i < 110; i++) {
                canvas.drawCircle(random.nextInt(1280), random.nextInt(220), .4f + random.nextFloat(), brush);
            }
        }
        brush.setAlpha(255);
        brush.setShader(new RadialGradient(lightX, lightY, 310,
                new int[]{0xDDFFE7AA, 0x62FF9D75, 0x00FFD2A3}, null, Shader.TileMode.CLAMP));
        canvas.drawCircle(lightX, lightY, 310, brush);
        color(0xFFFFF3CF);
        canvas.drawCircle(lightX, lightY, desert ? 86 : 55, brush);
        for (int i = 0; i < 16; i++) {
            float x = random.nextFloat() * 1380 - 100, y = 183 + random.nextFloat() * 158;
            color(0x2CFFF2DF);
            canvas.drawOval(x, y, x + 50 + random.nextFloat() * 190, y + random.nextFloat() * 5, brush);
        }
        if (desert) {
            dunes();
        } else {
            lake(sea, lightX);
        }
    }

    private void lake(boolean sea, int sun) {
        int distant = sea ? 0xFF539799 : 0xFF8277A8;
        ridge(distant, 0,280, 152,255, 293,303, 396,245, 537,340, 667,285, 772,324,
                840,290, 962,339, 1070,234, 1280,278);
        if (!sea) {
            // Three glaciated faces with a warm sunlit edge and a cool shadow edge.
            peak(568, 178, 243, 0xFF47578B, 0xFF887EB1);
            peak(1076, 151, 278, 0xFF514F86, 0xFFA07596);
            peak(370, 219, 196, 0xFF354879, 0xFF61689B);
        }
        ridge(sea ? 0xFF22687C : 0xFF334174, 0,207, 176,286, 330,324, 494,390,
                709,424, 840,387, 942,365, 1035,290, 1140,313, 1280,213);
        gradient(401, 720, sea ? 0xFF8ADFD3 : 0xFFBAA3C3,
                sea ? 0xFF218399 : 0xFF485E94, 0xFF13294C);
        canvas.drawRect(0, 401, 1280, 720, brush);
        for (int i = 0; i < 530; i++) {
            float y = 402 + random.nextFloat() * 250;
            float x = sun + (float) random.nextGaussian() * (22 + (y - 400) * .38f);
            color(i % 3 == 0 ? 0x68FFF4C1 : 0x35FFC5A8);
            canvas.drawRect(x, y, x + 2 + random.nextFloat() * 38, y + 1.4f, brush);
        }
        shore(false, 526, 301, !sea);
        shore(true, 366, 280, !sea);
        shore(false, 303, 348, true);
    }

    private void peak(int x, int y, int span, int shade, int lit) {
        int base = 410;
        ridge(shade, x-span,base, x-span/2,y+94, x-span/3,y+78, x,y, x+span,base);
        polygon(lit, x,y, x+span/4,y+58, x+span/3,y+50, x+span,base, x+span/2,base, x+34,y+80);
        polygon(0xFFFFD8C1, x,y, x+span/4,y+58, x+span/3,y+50, x+span/2,y+94,
                x+span/4,y+74, x+41,y+82, x+20,y+55);
        polygon(0xFFCECFEC, x,y, x+20,y+55, x-5,y+40, x-36,y+85, x-26,y+50, x-65,y+68);
    }

    private void shore(boolean right, int length, int height, boolean trees) {
        int save = canvas.save();
        if (right) { canvas.translate(1280, 0); canvas.scale(-1, 1); }
        color(height > 340 ? 0xFF0B203A : right ? 0xFF152B4D : 0xFF1F385F);
        path.reset();
        path.moveTo(0, height);
        for (int x = 0; x <= length; x += 4) {
            float y = height + (float) Math.pow(x / (float) length, .8) * (455 - height);
            path.lineTo(x, y);
            if (trees) {
                float size = (10 + random.nextFloat() * 65) * (1f - x / (float) length);
                path.lineTo(x + 2, y - size);
                path.lineTo(x + 5, y + 4);
            }
        }
        path.lineTo(0, 533);
        path.close();
        canvas.drawPath(path, brush);
        canvas.restoreToCount(save);
    }

    private void dunes() {
        int[] colors = {0xFFCA6954, 0xFFAA4946, 0xFF7E3A48, 0xFF542B46, 0xFF2C2036};
        for (int i = 0; i < colors.length; i++) {
            int y = 313 + i * 56;
            path.reset();
            path.moveTo(0, y);
            path.cubicTo(360, y - 170 + 50 * i, 800, y + 152, 1280, y - 95 + i * 6);
            path.lineTo(1280, 720);
            path.lineTo(0, 720);
            path.close();
            gradient(y - 90, y + 100, i == 0 ? 0xFFFFB962 : colors[i-1], colors[i]);
            canvas.drawPath(path, brush);
        }
    }

    private void color(int argb) {
        brush.setShader(null);
        brush.setColor(argb);
    }

    private void gradient(int y, int end, int... colors) {
        brush.setAlpha(255);
        brush.setShader(new LinearGradient(0, y, 0, end, colors, null, Shader.TileMode.CLAMP));
    }

    private void ridge(int color, int... xy) {
        polygonPath(color, xy);
        path.lineTo(xy[xy.length - 2], 720);
        path.lineTo(xy[0], 720);
        canvas.drawPath(path, brush);
    }

    private void polygon(int color, int... xy) {
        polygonPath(color, xy);
        canvas.drawPath(path, brush);
    }

    private void polygonPath(int color, int[] xy) {
        color(color);
        path.reset();
        path.moveTo(xy[0], xy[1]);
        for (int i = 2; i < xy.length; i += 2) path.lineTo(xy[i], xy[i + 1]);
    }
}
