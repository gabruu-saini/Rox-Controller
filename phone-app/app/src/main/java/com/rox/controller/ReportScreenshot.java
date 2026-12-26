package com.rox.controller;

import android.app.Activity;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.os.Handler;
import android.os.Looper;
import android.view.PixelCopy;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.widget.EditText;
import android.widget.TextView;

import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/** Only the activity window, never the display, keyboard or another dialog. */
final class ReportScreenshot {
    private ReportScreenshot() {}

    static void capture(Activity activity, BooleanSupplier allowed, Consumer<Bitmap> done) {
        Window window = activity.getWindow();
        View root = window.getDecorView();
        int w = root.getWidth(), h = root.getHeight();
        if (!allowed.getAsBoolean() || w <= 0 || h <= 0
                || (window.getAttributes().flags & WindowManager.LayoutParams.FLAG_SECURE) != 0) {
            done.accept(null);
            return;
        }
        float scale = Math.min(1f, 1280f / Math.max(w, h));
        Bitmap image;
        try {
            image = Bitmap.createBitmap(Math.round(w * scale), Math.round(h * scale), Bitmap.Config.ARGB_8888);
        } catch (RuntimeException | OutOfMemoryError e) {
            done.accept(null);
            return;
        }
        PixelCopy.OnPixelCopyFinishedListener finish = result -> {
            if (!allowed.getAsBoolean() || w != root.getWidth() || h != root.getHeight()) {
                done.accept(null);
                return;
            }
            try {
                Canvas canvas = new Canvas(image);
                canvas.scale(scale, scale);
                if (result != PixelCopy.SUCCESS) root.draw(canvas);
                Paint mask = new Paint();
                // Never use a translucent glass surface for redaction.
                mask.setColor(UiKit.Colors.applyAlpha(new UiKit.Colors(activity).onSurface, 255));
                maskSensitiveText(root, canvas, mask);
            } catch (RuntimeException | OutOfMemoryError e) {
                done.accept(null);
                return;
            }
            done.accept(image);
        };
        try {
            PixelCopy.request(window, image, finish, new Handler(Looper.getMainLooper()));
        } catch (IllegalArgumentException | IllegalStateException e) {
            finish.onPixelCopyFinished(PixelCopy.ERROR_UNKNOWN);
        }
    }

    private static void maskSensitiveText(View view, Canvas canvas, Paint mask) {
        if (!view.isShown()) return;
        if (view instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) view;
            for (int i = 0; i < group.getChildCount(); i++) maskSensitiveText(group.getChildAt(i), canvas, mask);
        } else if (view instanceof TextView) {
            if (!(view instanceof EditText)) {
                String text = ((TextView) view).getText().toString();
                if (text.equals(DiagnosticRedactor.redact(text))) return;
            }
            int[] xy = new int[2];
            view.getLocationInWindow(xy);
            canvas.drawRect(xy[0] - 4, xy[1] - 4, xy[0] + view.getWidth() + 4,
                    xy[1] + view.getHeight() + 4, mask);
        }
    }
}
