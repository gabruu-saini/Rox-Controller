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
    final int surface, surfaceLow, surfaceContainer, surfaceHigh, surfaceHighest, backdropMid, backdropEnd;
    final int onSurface, onSurfaceVariant, onSurfaceMuted, outlineVariant;
    final int primary, onPrimary, primaryContainer, onPrimaryContainer;
    final int secondaryContainer, onSecondaryContainer, tertiaryContainer, onTertiaryContainer;
    final int green, warningBg, warningFg, error, errorContainer, edge, ripple, scrim;

    interface AccentSource {
        int get(int resource, int fallback);
    }

    RoxTheme(UiStyle style, boolean dark, AccentSource accent) {
        this.dark = dark;
        glass = style == UiStyle.IOS_GLASS;
        if (glass) {
            surface = dark ? 0xFF0A1326 : 0xFFD6E7FC;
            backdropEnd = dark ? 0xFF23213E : 0xFFECE4FA;
            surfaceLow = dark ? 0xC7212B42 : 0xABFFFFFF;
            surfaceContainer = dark ? 0xCD29334A : 0xC5FFFFFF;
            surfaceHigh = dark ? 0xE0354058 : 0xDDE1EBFA;
            surfaceHighest = dark ? 0xEE414B64 : 0xE6D1DFF3;
            onSurface = dark ? 0xFFF7FAFF : 0xFF101B31;
            onSurfaceVariant = dark ? 0xFFE0E9FC : 0xFF314461;
            onSurfaceMuted = dark ? 0xFFCED9F1 : 0xFF465774;
            outlineVariant = dark ? 0xFF6C7993 : 0xFF98AAC6;
            primary = dark ? 0xFF9AD2FF : 0xFF004EAF;
            onPrimary = dark ? 0xFF002948 : 0xFFFFFFFF;
            primaryContainer = dark ? 0xFF164880 : 0xFFC7DFFF;
            onPrimaryContainer = dark ? 0xFFEDF6FF : 0xFF003B82;
            secondaryContainer = dark ? 0xFF234D62 : 0xFFC1E9F5;
            onSecondaryContainer = dark ? 0xFFD7F6FF : 0xFF003F57;
            tertiaryContainer = dark ? 0xFF4A3975 : 0xFFE1D9FF;
            onTertiaryContainer = dark ? 0xFFF5ECFF : 0xFF452983;
        } else {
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
            tertiaryContainer = accent.get(dark ? android.R.color.system_accent3_700 : android.R.color.system_accent3_100,
                    dark ? 0xFF563E5C : 0xFFFAD8FD);
            onTertiaryContainer = readable(dark ? 0xFFFAD8FD : 0xFF43234E, tertiaryContainer);
        }
        backdropMid = glass ? (dark ? 0xFF112944 : 0xFFDBF4F9) : surface;
        green = dark ? 0xFF85E6A5 : 0xFF006236;
        warningBg = dark ? 0xFF443514 : 0xFFFFEBBB;
        warningFg = dark ? 0xFFFFE08A : 0xFF684600;
        error = dark ? 0xFFFFBDB8 : 0xFF941529;
        errorContainer = dark ? 0xFF55272E : 0xFFFFDAD9;
        edge = dark ? 0x45FFFFFF : 0xEEFFFFFF;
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
        int[] stops = c.glass
                ? new int[]{c.surface, c.backdropMid, c.backdropEnd}
                : new int[]{c.surface, c.surface};
        return new GradientDrawable(GradientDrawable.Orientation.TL_BR, stops);
    }

    GradientDrawable shapeFor(Context ctx, int fill, float top, float bottom) {
        GradientDrawable shape = new GradientDrawable();
        boolean frost = glass && (fill == surfaceLow || fill == surfaceContainer
                || fill == surfaceHigh || fill == surfaceHighest);
        if (frost) {
            shape.setOrientation(GradientDrawable.Orientation.TL_BR);
            shape.setColors(new int[]{highlight(fill), fill});
            shape.setStroke(UiKit.dp(ctx, 1), edge);
        } else {
            shape.setColor(fill);
        }
        float t = UiKit.dp(ctx, radius(top)), b = UiKit.dp(ctx, radius(bottom));
        if (t == b) shape.setCornerRadius(t);
        else shape.setCornerRadii(new float[]{t, t, t, t, b, b, b, b});
        return shape;
    }

    int highlight(int fill) {
        // Glass tones are bounded so this small specular lift remains within sRGB.
        return applyAlpha(dark ? fill + 0x0007090C : fill, Math.min(255, (fill >>> 24) + 32));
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
