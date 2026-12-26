package com.rox.controller.tv;

import android.content.Context;
import android.content.res.Configuration;
import android.graphics.Bitmap;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;

import java.lang.ref.WeakReference;
import java.util.ArrayList;

/** One palette and one small shared backdrop sample per launcher, never the foreground UI. */
final class TvTheme {
    final boolean glass, dark, liquid;
    final int ink, secondary, accent, onAccent, surface, focus, tint, canvas, scrim;
    private final ArrayList<WeakReference<Frost>> glassSurfaces = new ArrayList<>();
    private Bitmap sample;

    static TvTheme of(Context context) {
        if (context instanceof HomeActivity home && home.theme != null) return home.theme;
        return from(context, RuntimeConfig.load(context));
    }

    static TvTheme from(Context context, RuntimeConfig.Config cfg) {
        return new TvTheme(cfg.uiStyle, cfg.themeMode, cfg.glassFinish,
                context.getResources().getConfiguration().uiMode);
    }

    TvTheme(String style, String mode, String finish, int uiMode) {
        glass = "ios_glass".equals(style);
        liquid = glass && !"frosted".equals(finish);
        dark = "system".equals(mode)
                ? (uiMode & Configuration.UI_MODE_NIGHT_MASK) != Configuration.UI_MODE_NIGHT_NO
                : !"light".equals(mode);
        canvas = dark ? 0xFF0B1120 : 0xFFE5EEFF;
        ink = dark ? 0xFFF9FAFF : 0xFF0B182C;
        secondary = dark ? 0xFFE0E8FB : 0xFF22324A;
        surface = dark ? 0xFF202C42 : 0xFFEDF2FC;
        accent = dark ? 0xFFB0D6FF : 0xFF194D99;
        onAccent = dark ? 0xFF082647 : 0xFFFFFFFF;
        focus = dark ? 0xFFFFFFFF : 0xFF082D76;
        scrim = dark ? 0xB80A1121 : 0xCFF1F6FF;
        tint = dark ? (liquid ? 0xCB081831 : 0xDE263450)
                : (liquid ? 0xCFF3F8FF : 0xE0E7F1FF);
    }

    Drawable dock(Context ctx) {
        // Banner artwork is opaque. Let the wider dock margins carry more of the wallpaper.
        return surface(ctx, glass ? 30 : 20, liquid ? (dark ? 0x79091A3D : 0x83EAF5FF) : tint);
    }

    Drawable panel(Context ctx, int radiusDp) {
        return surface(ctx, radiusDp, tint);
    }

    private Drawable surface(Context ctx, int radiusDp, int wash) {
        int radius = Ui.dp(ctx, radiusDp);
        if (!glass) return Ui.rounded(surface, radius, 0, 0);
        Frost layer = new Frost(this, radius, ctx.getResources().getDisplayMetrics().density, wash);
        layer.setSource(sample);
        glassSurfaces.add(new WeakReference<>(layer));
        return layer;
    }

    void setSample(Bitmap bitmap) {
        sample = bitmap;
        for (int i = glassSurfaces.size() - 1; i >= 0; i--) {
            Frost layer = glassSurfaces.get(i).get();
            if (layer == null) glassSurfaces.remove(i);
            else layer.setSource(bitmap);
        }
    }

    GradientDrawable protection() {
        // Leave the middle of the illustration unobstructed. Protect the title and dock edges.
        return new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                new int[]{scrim, scrim, dark ? 0x27061329 : 0x36F1F6FF, 0, 0, 0, scrim});
    }
}
