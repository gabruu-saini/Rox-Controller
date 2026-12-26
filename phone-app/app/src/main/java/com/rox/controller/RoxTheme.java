package com.rox.controller;

import android.app.AlertDialog;
import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.InsetDrawable;
import android.graphics.drawable.LayerDrawable;
import android.os.Build;
import android.view.View;
import android.view.Window;
import android.view.WindowInsetsController;
import android.widget.Switch;

/** Immutable resolved roles. Palette selection and WCAG math also run on the host JVM. */
class RoxTheme {
    final boolean glass, dark;
    final GlassFinish finish;
    final int[] orbs;
    final int indicator, onIndicator;
    final int surface, surfaceLow, surfaceContainer, surfaceHigh, surfaceHighest, backdropMid, backdropEnd;
    final int onSurface, onSurfaceVariant, onSurfaceMuted, outlineVariant;
    final int primary, onPrimary, primaryContainer, onPrimaryContainer;
    final int secondaryContainer, onSecondaryContainer, tertiaryContainer, onTertiaryContainer;
    final int green, warningBg, warningFg, error, errorContainer, edge, ripple, scrim;

    interface AccentSource {
        int get(int resource, int fallback);
    }

    RoxTheme(UiStyle style, boolean dark, AccentSource accent) {
        this(style, dark, GlassFinish.LIQUID, accent);
    }

    RoxTheme(UiStyle style, boolean dark, GlassFinish finish, AccentSource accent) {
        this.finish = finish;
        this.dark = dark;
        glass = style == UiStyle.IOS_GLASS;
        if (glass) {
            boolean liquid = finish == GlassFinish.LIQUID;
            surface = dark ? 0xFF070C1B : 0xFFF3F7FC;
            backdropEnd = dark ? 0xFF0E1224 : 0xFFECECF9;
            orbs = dark ? new int[]{0xFF393F94, 0xFF04596B, 0xFF513783}
                    : new int[]{0xFFA3C8FF, 0xFF89D7E8, 0xFFC3ABF5};
            surfaceLow = dark ? (liquid ? 0x38344664 : 0x982A354F)
                    : (liquid ? 0x32F7FCFF : 0x8BF3FAFF);
            surfaceContainer = dark ? (liquid ? 0x463C4869 : 0xAA34405D)
                    : (liquid ? 0x42F5FAFF : 0x8BF2F7FF);
            surfaceHigh = dark ? (liquid ? 0x66475677 : 0xB5414E6B)
                    : (liquid ? 0x63E1EEFF : 0xA9DCE8F8);
            surfaceHighest = dark ? 0xAA47516A : 0xA6D1DFF3;
            indicator = dark ? (liquid ? 0x574378CD : 0x624576B4)
                    : (liquid ? 0x55346BD5 : 0x514974CA);
            onIndicator = dark ? 0xFFFFFFFF : 0xFF071F51;
            onSurface = dark ? 0xFFF7FAFF : 0xFF101B31;
            onSurfaceVariant = dark ? 0xFFF1F5FF : 0xFF1F324D;
            onSurfaceMuted = dark ? 0xFFE2ECFF : 0xFF2D3E58;
            outlineVariant = dark ? 0xFF6C7993 : 0xFF98AAC6;
            primary = dark ? 0xFFBBE5FF : 0xFF003A89;
            onPrimary = dark ? 0xFF002948 : 0xFFFFFFFF;
            primaryContainer = dark ? 0xFF164880 : 0xFFC7DFFF;
            onPrimaryContainer = dark ? 0xFFEDF6FF : 0xFF003B82;
            secondaryContainer = dark ? 0xFF234D62 : 0xFFC1E9F5;
            onSecondaryContainer = dark ? 0xFFD7F6FF : 0xFF003F57;
            tertiaryContainer = dark ? 0xFF4A3975 : 0xFFE1D9FF;
            onTertiaryContainer = dark ? 0xFFF5ECFF : 0xFF452983;
        } else {
            orbs = new int[0];
            surface = dark ? 0xFF111318 : 0xFFF9F9FF;
            backdropEnd = surface;
            surfaceLow = dark ? 0xFF191C22 : 0xFFF2F3FB;
            surfaceContainer = dark ? 0xFF1E2128 : 0xFFECEDF6;
            surfaceHigh = dark ? 0xFF292D35 : 0xFFE6E8F0;
            surfaceHighest = dark ? 0xFF343840 : 0xFFE0E2EB;
            onSurface = dark ? 0xFFE4E7F0 : 0xFF191C22;
            onSurfaceVariant = dark ? 0xFFC4CAD9 : 0xFF404755;
            onSurfaceMuted = dark ? 0xFFB1B9CB : 0xFF50596A;
            outlineVariant = dark ? 0xFF565E70 : 0xFFADB4C4;
            // Android 12+ wallpaper tones; retain the authored role if an OEM pair fails AA.
            int fallback = dark ? 0xFFAEC6FF : 0xFF365A99;
            int key = accent.get(dark ? android.R.color.system_accent1_200 : android.R.color.system_accent1_700, fallback);
            primary = contrast(key, surfaceHighest) >= 4.5 ? key : fallback;
            onPrimary = readable(dark ? 0xFF112E62 : 0xFFFFFFFF, primary);
            primaryContainer = accent.get(dark ? android.R.color.system_accent1_700 : android.R.color.system_accent1_100,
                    dark ? 0xFF2B4679 : 0xFFD9E2FF);
            onPrimaryContainer = readable(dark ? 0xFFE0E9FF : 0xFF102A54, primaryContainer);
            secondaryContainer = accent.get(dark ? android.R.color.system_accent2_700 : android.R.color.system_accent2_100,
                    dark ? 0xFF3D4759 : 0xFFD9E3F9);
            onSecondaryContainer = readable(dark ? 0xFFE0E9FC : 0xFF172C47, secondaryContainer);
            indicator = secondaryContainer;
            onIndicator = onSecondaryContainer;
            tertiaryContainer = accent.get(dark ? android.R.color.system_accent3_700 : android.R.color.system_accent3_100,
                    dark ? 0xFF563E5C : 0xFFFAD8FD);
            onTertiaryContainer = readable(dark ? 0xFFFAD8FD : 0xFF43234E, tertiaryContainer);
        }
        backdropMid = glass ? (dark ? 0xFF101830 : 0xFFE6F2FC) : surface;
        green = dark ? 0xFF85E6A5 : 0xFF006236;
        warningBg = dark ? 0xFF443514 : 0xFFFFEBBB;
        warningFg = dark ? 0xFFFFE08A : 0xFF684600;
        error = dark ? 0xFFFFBDB8 : 0xFF941529;
        errorContainer = dark ? 0xFF55272E : 0xFFFFDAD9;
        edge = dark ? 0x36FFFFFF : 0xB8FFFFFF;
        ripple = dark ? 0x26FFFFFF : 0x200A224B;
        scrim = dark ? 0xA6000000 : 0x6321324D;
    }

    static int applyAlpha(int color, int alpha) {
        return (color & 0x00FFFFFF) | (alpha << 24);
    }

    private static int readable(int preferred, int fill) {
        if (contrast(preferred, fill) >= 4.5) return preferred;
        return contrast(Color.BLACK, fill) >= 4.5 ? Color.BLACK : Color.WHITE;
    }

    static double contrast(int a, int b) {
        double x = luminance(a), y = luminance(b);
        return (Math.max(x, y) + 0.05) / (Math.min(x, y) + 0.05);
    }

    private static double luminance(int rgb) {
        return 0.2126 * linear(rgb >> 16) + 0.7152 * linear(rgb >> 8) + 0.0722 * linear(rgb);
    }

    private static double linear(int channel) {
        double v = (channel & 255) / 255.0;
        return v <= 0.04045 ? v / 12.92 : Math.pow((v + 0.055) / 1.055, 2.4);
    }

    static boolean isDark(Context c) {
        return Appearance.load(c).mode.isDark(c.getResources().getConfiguration().uiMode);
    }

    static AlertDialog.Builder alert(Context ctx) {
        UiKit.Colors c = UiKit.colors(ctx);
        int theme = c.dark ? android.R.style.Theme_Material_Dialog_Alert
                : android.R.style.Theme_Material_Light_Dialog_Alert;
        return new AlertDialog.Builder(ctx, theme) {
            @Override public AlertDialog create() {
                AlertDialog dialog = super.create();
                // Keep platform layout, focus and dismissal semantics, but not its fixed teal actions.
                GradientDrawable panel = backdrop(c);
                panel.setCornerRadius(UiKit.dp(ctx, c.glass ? 22 : 28));
                if (c.glass) panel.setStroke(UiKit.dp(ctx, 1), c.edge);
                dialog.getWindow().setBackgroundDrawable(new InsetDrawable(panel, UiKit.dp(ctx, 16)));
                dialog.setOnShowListener(ignored -> {
                    for (int id : new int[]{AlertDialog.BUTTON_POSITIVE, AlertDialog.BUTTON_NEGATIVE,
                            AlertDialog.BUTTON_NEUTRAL}) {
                        android.widget.Button action = dialog.getButton(id);
                        if (action != null) {
                            action.setTextColor(c.primary);
                            action.setMinHeight(UiKit.dp(ctx, 48));
                        }
                    }
                });
                return dialog;
            }
        };
    }

    static int sheetTheme(Context c) {
        return isDark(c) ? android.R.style.Theme_Material_Dialog_NoActionBar
                : android.R.style.Theme_Material_Light_Dialog_NoActionBar;
    }

    static int fullscreenTheme(Context c) {
        return isDark(c) ? R.style.AppThemeDark : R.style.AppThemeLight;
    }

    static GradientDrawable backdrop(UiKit.Colors c) {
        if (c.glass) return new AmbientBackdrop(c);
        return new GradientDrawable(GradientDrawable.Orientation.TL_BR, new int[]{c.surface, c.surface});
    }

    GradientDrawable shapeFor(Context ctx, int fill, float top, float bottom) {
        float t = UiKit.dp(ctx, radius(top)), b = UiKit.dp(ctx, radius(bottom));
        boolean optical = glass && (fill == surfaceLow || fill == surfaceContainer
                || fill == surfaceHigh || fill == surfaceHighest || fill == indicator);
        GradientDrawable shape = optical
                ? new GlassSurface(this, fill, t, b, ctx.getResources().getDisplayMetrics().density)
                : new GradientDrawable();
        if (!optical) shape.setColor(fill);
        if (t == b) shape.setCornerRadius(t);
        else shape.setCornerRadii(new float[]{t, t, t, t, b, b, b, b});
        return shape;
    }

    int highlight(int fill) {
        return over(dark ? 0x0DFFFFFF : 0x32FFFFFF, fill);
    }

    /** Straight-alpha source-over, including stacked translucent fills. */
    static int over(int fg, int bg) {
        int a = fg >>> 24, b = bg >>> 24;
        int weight = a * 255 + b * (255 - a);
        if (weight == 0) return 0;
        int result = ((weight + 127) / 255) << 24;
        for (int shift = 0; shift <= 16; shift += 8) {
            int f = (fg >> shift) & 255, g = (bg >> shift) & 255;
            result |= ((f * a * 255 + g * b * (255 - a) + weight / 2) / weight) << shift;
        }
        return result;
    }

    private float radius(float dp) {
        if (!glass || dp < 12 || dp > 32) return dp;
        return Math.max(20, Math.min(24, dp));
    }

    @SuppressWarnings("deprecation")
    static void applyBars(Window w, UiKit.Colors c) {
        if (w == null) return;
        w.setStatusBarColor(Build.VERSION.SDK_INT >= 30 ? Color.TRANSPARENT : c.surface);
        w.setNavigationBarColor(Build.VERSION.SDK_INT >= 30 ? Color.TRANSPARENT : c.surfaceLow);
        if (Build.VERSION.SDK_INT >= 30) {
            int mask = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
                    | WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS;
            // PhoneWindow requires an initialized decor, including before Dialog.show().
            w.getDecorView();
            WindowInsetsController controller = w.getInsetsController();
            if (controller != null) controller.setSystemBarsAppearance(c.dark ? 0 : mask, mask);
        } else {
            int mask = View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR | View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR;
            View decor = w.getDecorView();
            int flags = decor.getSystemUiVisibility();
            decor.setSystemUiVisibility(c.dark ? flags & ~mask : flags | mask);
        }
    }

    static void styleSwitch(Switch sw) {
        Context ctx = sw.getContext();
        UiKit.Colors c = new UiKit.Colors(ctx);
        int[][] states = {{android.R.attr.state_checked}, {}};
        int on = c.glass ? (c.dark ? 0xFF148A59 : 0xFF00834E) : c.primary;
        int off = c.glass ? (c.dark ? 0xFF626A79 : 0xFF828B9B) : c.surfaceHighest;
        GradientDrawable track = new GradientDrawable();
        track.setSize(UiKit.dp(ctx, 52), UiKit.dp(ctx, 32));
        track.setCornerRadius(UiKit.dp(ctx, 16));
        track.setColor(new ColorStateList(states, new int[]{on, off}));
        if (!c.glass) track.setStroke(UiKit.dp(ctx, 2),
                new ColorStateList(states, new int[]{on, c.onSurfaceMuted}));
        GradientDrawable thumb = new GradientDrawable();
        thumb.setShape(GradientDrawable.OVAL);
        thumb.setSize(UiKit.dp(ctx, 26), UiKit.dp(ctx, 26));
        thumb.setColor(c.glass ? ColorStateList.valueOf(Color.WHITE)
                : new ColorStateList(states, new int[]{c.onPrimary, c.onSurfaceMuted}));
        sw.setSplitTrack(false);
        sw.setTrackTintList(null);
        sw.setThumbTintList(null);
        sw.setTrackDrawable(track);
        LayerDrawable inset = new LayerDrawable(new android.graphics.drawable.Drawable[]{thumb});
        int gap = UiKit.dp(ctx, 3);
        inset.setLayerInset(0, gap, gap, gap, gap);
        sw.setThumbDrawable(inset);
        // If the wizard rebinds an already-checked switch there is no checked-change event.
        track.setState(sw.getDrawableState());
        inset.setState(sw.getDrawableState());
        sw.setSwitchMinWidth(UiKit.dp(ctx, 52));
        sw.setMinimumHeight(UiKit.dp(ctx, 48));
    }
}
