package com.rox.controller.tv;

import android.app.AppOpsManager;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.graphics.Color;
import android.graphics.PixelFormat;
import android.hardware.input.InputManager;
import android.os.Build;
import android.provider.Settings;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.FrameLayout;

/**
 * Owns at most one passive software dim surface (global TYPE_APPLICATION_OVERLAY OR in-launcher View).
 * Uses FLAG_NOT_FOCUSABLE | FLAG_NOT_TOUCHABLE | FLAG_LAYOUT_IN_SCREEN and never stacks surfaces.
 */
final class BrightnessDimmer {
    private static final int OVERLAY_FILL = Color.argb(BrightnessPolicy.MAX_DIM_ALPHA, 0, 0, 0);

    interface Observer {
        void onPermissionChanged();
        void onScreenChanged();
    }

    private final Context appCtx;
    private final WindowManager wm;
    private final AppOpsManager appOps;
    private final Observer observer;
    private final AppOpsManager.OnOpChangedListener opListener;

    private View overlayView;
    private WindowManager.LayoutParams overlayParams;
    private int currentOverlayAlpha;

    private FrameLayout homeRoot;
    private View localView;
    private int currentLocalAlpha;

    private boolean listeningAppOps;
    private boolean listeningScreen;

    private final BroadcastReceiver screenReceiver = new BroadcastReceiver() {
        @Override public void onReceive(Context context, Intent intent) {
            observer.onScreenChanged();
        }
    };

    BrightnessDimmer(Context context, Observer observer) {
        this.appCtx = context.getApplicationContext();
        this.wm = (WindowManager) this.appCtx.getSystemService(Context.WINDOW_SERVICE);
        this.appOps = (AppOpsManager) this.appCtx.getSystemService(Context.APP_OPS_SERVICE);
        this.observer = observer;
        this.opListener = (op, pkg) -> {
            if (AppOpsManager.OPSTR_SYSTEM_ALERT_WINDOW.equals(op) && appCtx.getPackageName().equals(pkg)) {
                observer.onPermissionChanged();
            }
        };
    }

    boolean canOverlay() {
        try {
            return wm != null && Settings.canDrawOverlays(appCtx);
        } catch (Throwable ignored) {
            return false;
        }
    }

    float maxObscuringOpacity() {
        if (Build.VERSION.SDK_INT >= 31) {
            try {
                InputManager im = (InputManager) appCtx.getSystemService(Context.INPUT_SERVICE);
                if (im != null) return im.getMaximumObscuringOpacityForTouch();
            } catch (Throwable ignored) {
            }
        }
        return 1f;
    }

    void attachHome(FrameLayout root, int insertBeforeIndex) {
        if (root == null) return;
        if (homeRoot == root && localView != null && localView.getParent() == root) return;
        detachHome(homeRoot);
        homeRoot = root;
        View v = createPassiveView();
        v.setBackgroundColor(Color.TRANSPARENT);
        v.setVisibility(View.GONE);
        int idx = Math.max(0, Math.min(insertBeforeIndex, root.getChildCount()));
        root.addView(v, idx, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        localView = v;
        currentLocalAlpha = 0;
    }

    void detachHome(FrameLayout root) {
        if (root != null && homeRoot != root) return;
        if (localView != null) {
            localView.setVisibility(View.GONE);
            localView.setBackgroundColor(Color.TRANSPARENT);
            if (localView.getParent() instanceof ViewGroup parent) {
                try { parent.removeView(localView); } catch (Throwable ignored) {}
            }
            localView = null;
        }
        homeRoot = null;
        currentLocalAlpha = 0;
    }

    boolean hasHomeSink() {
        return homeRoot != null && localView != null && localView.getParent() == homeRoot;
    }

    boolean applyOverlay(int hybridAlpha) {
        int clamped = BrightnessPolicy.capForObscuringOpacity(hybridAlpha, maxObscuringOpacity());
        if (clamped <= 0) {
            clearAll();
            return true;
        }
        clearLocal();
        if (wm == null || !canOverlay()) {
            clearOverlay();
            return false;
        }
        float winAlpha = BrightnessPolicy.windowAlphaFor(clamped);
        try {
            if (overlayView == null) {
                View v = createPassiveView();
                v.setBackgroundColor(OVERLAY_FILL);
                WindowManager.LayoutParams lp = new WindowManager.LayoutParams(
                        WindowManager.LayoutParams.MATCH_PARENT,
                        WindowManager.LayoutParams.MATCH_PARENT,
                        WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                                | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                                | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                        PixelFormat.TRANSLUCENT);
                lp.alpha = winAlpha;
                wm.addView(v, lp);
                overlayView = v;
                overlayParams = lp;
                currentOverlayAlpha = clamped;
                attachObservers();
            } else if (currentOverlayAlpha != clamped) {
                overlayParams.alpha = winAlpha;
                wm.updateViewLayout(overlayView, overlayParams);
                currentOverlayAlpha = clamped;
            }
            return true;
        } catch (Throwable ignored) {
            clearOverlay();
            return false;
        }
    }

    boolean applyLauncher(int alpha) {
        int clamped = BrightnessPolicy.clampAlpha(alpha);
        if (clamped <= 0) {
            clearAll();
            return true;
        }
        // Detach global overlay first so surfaces can never stack.
        if (!clearOverlay()) {
            return false;
        }
        if (!hasHomeSink()) return false;
        if (currentLocalAlpha != clamped || localView.getVisibility() != View.VISIBLE) {
            localView.setBackgroundColor(Color.argb(clamped, 0, 0, 0));
            localView.setVisibility(View.VISIBLE);
            currentLocalAlpha = clamped;
        }
        return true;
    }

    void clearAll() {
        clearOverlay();
        clearLocal();
    }

    private boolean clearOverlay() {
        detachObservers();
        if (overlayView == null) {
            currentOverlayAlpha = 0;
            return true;
        }
        View v = overlayView;
        v.setVisibility(View.GONE);
        if (overlayParams != null) overlayParams.alpha = 0f;
        boolean removed = true;
        if (wm != null) {
            try {
                wm.removeViewImmediate(v);
            } catch (IllegalArgumentException alreadyGone) {
                removed = true;
            } catch (Throwable ambiguous) {
                removed = false;
            }
        }
        overlayView = null;
        overlayParams = null;
        currentOverlayAlpha = 0;
        return removed;
    }

    private void clearLocal() {
        if (localView != null && (currentLocalAlpha != 0 || localView.getVisibility() != View.GONE)) {
            localView.setVisibility(View.GONE);
            localView.setBackgroundColor(Color.TRANSPARENT);
            currentLocalAlpha = 0;
        }
    }

    private View createPassiveView() {
        View v = new View(appCtx);
        v.setFocusable(false);
        v.setFocusableInTouchMode(false);
        v.setClickable(false);
        v.setLongClickable(false);
        v.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS);
        return v;
    }

    private void attachObservers() {
        if (!listeningAppOps && appOps != null) {
            try {
                appOps.startWatchingMode(AppOpsManager.OPSTR_SYSTEM_ALERT_WINDOW, appCtx.getPackageName(), opListener);
                listeningAppOps = true;
            } catch (Throwable ignored) {}
        }
        if (!listeningScreen) {
            try {
                IntentFilter f = new IntentFilter();
                f.addAction(Intent.ACTION_SCREEN_OFF);
                f.addAction(Intent.ACTION_USER_PRESENT);
                appCtx.registerReceiver(screenReceiver, f);
                listeningScreen = true;
            } catch (Throwable ignored) {}
        }
    }

    private void detachObservers() {
        if (listeningAppOps && appOps != null) {
            try { appOps.stopWatchingMode(opListener); } catch (Throwable ignored) {}
            listeningAppOps = false;
        }
        if (listeningScreen) {
            try { appCtx.unregisterReceiver(screenReceiver); } catch (Throwable ignored) {}
            listeningScreen = false;
        }
    }
}
