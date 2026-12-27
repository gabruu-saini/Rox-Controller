package com.rox.controller.tv;

import android.app.Activity;
import android.app.Dialog;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.net.wifi.WifiInfo;
import android.net.wifi.WifiManager;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.util.Collections;
import java.util.Locale;

/**
 * In-launcher "Pair Phone (QR)" modal rendered inside HomeActivity (no SYSTEM_ALERT_WINDOW needed).
 * Generates a fresh 128-bit single-use OTP (120s TTL) and displays rox://pair?h=<ip>&p=8080&otp=<otp>
 * using the zero-dependency {@link QrEncoder}.
 */
final class QrPairDialog {
    private final Activity activity;
    private final Handler main = new Handler(Looper.getMainLooper());
    private Dialog dialog;
    private TextView countdownTv;
    private Runnable tickRunnable;
    private Runnable onDismissCallback;

    QrPairDialog(Activity activity) {
        this.activity = activity;
    }

    void show() {
        show(null);
    }

    void show(Runnable onDismiss) {
        dismiss();
        if (activity.isFinishing() || activity.isDestroyed()) return;
        onDismissCallback = onDismiss;

        String ip = localIpv4(activity);
        if (ip.isEmpty()) ip = "127.0.0.1";
        String otp = PhoneServer.issueQrOtp();
        String payload = "rox://pair?h=" + ip + "&p=" + PhoneServer.PORT + "&otp=" + otp;

        Bitmap qrBmp = renderQrBitmap(QrEncoder.encode(payload), 8, 4);

        Dialog d = new Dialog(activity, android.R.style.Theme_DeviceDefault_NoActionBar);
        d.requestWindowFeature(Window.FEATURE_NO_TITLE);
        Window w = d.getWindow();
        if (w != null) {
            w.setBackgroundDrawable(new ColorDrawable(0xCC0B0B10));
        }

        LinearLayout outer = new LinearLayout(activity);
        outer.setOrientation(LinearLayout.VERTICAL);
        outer.setGravity(Gravity.CENTER);
        outer.setPadding(Ui.dp(activity, 32), Ui.dp(activity, 24), Ui.dp(activity, 32), Ui.dp(activity, 24));

        LinearLayout card = new LinearLayout(activity);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setGravity(Gravity.CENTER_HORIZONTAL);
        GradientDrawable cardBg = new GradientDrawable();
        cardBg.setColor(0xFF16161D);
        cardBg.setCornerRadius(Ui.dp(activity, 22));
        cardBg.setStroke(Math.max(1, Ui.dp(activity, 1)), 0x33FFFFFF);
        card.setBackground(cardBg);
        card.setPadding(Ui.dp(activity, 28), Ui.dp(activity, 24), Ui.dp(activity, 28), Ui.dp(activity, 24));

        TextView title = new TextView(activity);
        title.setText("Pair Phone via QR");
        title.setTextColor(Color.WHITE);
        title.setTextSize(22);
        title.setTypeface(null, Typeface.BOLD);
        card.addView(title);

        TextView sub = new TextView(activity);
        sub.setText("Open Rox Controller on your phone and tap Scan TV QR");
        sub.setTextColor(0xB8FFFFFF);
        sub.setTextSize(14);
        sub.setGravity(Gravity.CENTER);
        sub.setPadding(0, Ui.dp(activity, 6), 0, Ui.dp(activity, 16));
        card.addView(sub);

        ImageView qrView = new ImageView(activity);
        qrView.setImageBitmap(qrBmp);
        qrView.setScaleType(ImageView.ScaleType.FIT_CENTER);
        GradientDrawable qrFrame = new GradientDrawable();
        qrFrame.setColor(Color.WHITE);
        qrFrame.setCornerRadius(Ui.dp(activity, 12));
        qrView.setBackground(qrFrame);
        int qPad = Ui.dp(activity, 8);
        qrView.setPadding(qPad, qPad, qPad, qPad);
        int qrPx = Ui.dp(activity, 240);
        card.addView(qrView, new LinearLayout.LayoutParams(qrPx, qrPx));

        TextView meta = new TextView(activity);
        meta.setText(ip + ":" + PhoneServer.PORT);
        meta.setTextColor(Color.WHITE);
        meta.setTextSize(15);
        meta.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        meta.setPadding(0, Ui.dp(activity, 14), 0, Ui.dp(activity, 2));
        card.addView(meta);

        TextView otpTv = new TextView(activity);
        otpTv.setText("Code: " + otp);
        otpTv.setTextColor(0xFF9EB4FF);
        otpTv.setTextSize(12);
        otpTv.setTypeface(Typeface.MONOSPACE);
        otpTv.setPadding(0, 0, 0, Ui.dp(activity, 6));
        card.addView(otpTv);

        countdownTv = new TextView(activity);
        countdownTv.setTextColor(0x99FFFFFF);
        countdownTv.setTextSize(13);
        card.addView(countdownTv);

        TextView closeBtn = new TextView(activity);
        closeBtn.setText("Close");
        closeBtn.setTextColor(Color.BLACK);
        closeBtn.setTextSize(15);
        closeBtn.setTypeface(null, Typeface.BOLD);
        closeBtn.setGravity(Gravity.CENTER);
        closeBtn.setPadding(Ui.dp(activity, 24), 0, Ui.dp(activity, 24), 0);
        closeBtn.setMinimumWidth(Ui.dp(activity, 120));
        closeBtn.setFocusable(true);
        closeBtn.setContentDescription("Close QR pairing dialog");
        closeBtn.setBackground(Ui.rounded(0xFFFFFFFF, Ui.dp(activity, 12), Ui.dp(activity, 2), 0xFF9EB4FF));
        closeBtn.setOnClickListener(v -> dismiss());
        closeBtn.setOnKeyListener((v, code, ev) -> {
            if (FocusLinks.isConfirmKey(code)) {
                if (FocusGraph.acceptPress(ev.getAction() == KeyEvent.ACTION_DOWN, ev.getRepeatCount())) {
                    dismiss();
                }
                return true;
            }
            return false;
        });
        LinearLayout.LayoutParams closeLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, Ui.dp(activity, 44));
        closeLp.topMargin = Ui.dp(activity, 14);
        card.addView(closeBtn, closeLp);

        outer.addView(card, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        d.setContentView(outer);
        d.setOnKeyListener((dlg, code, ev) -> {
            if (FocusLinks.isBackKey(code)) {
                if (FocusGraph.acceptPress(ev.getAction() == KeyEvent.ACTION_DOWN, ev.getRepeatCount())) {
                    if (FocusGraph.back(FocusGraph.Surface.QR_DIALOG) == FocusGraph.BackAction.DISMISS_QR) {
                        dismiss();
                    }
                }
                return true;
            }
            return false;
        });
        d.setOnDismissListener(ignored -> cleanup());

        PhoneServer.setOnQrPairedListener(this::dismiss);
        dialog = d;
        FocusLinks.bind(java.util.Collections.singletonList(new View[]{closeBtn}), 0, false);
        d.show();
        FocusLinks.focus(closeBtn);
        startTick();
    }

    boolean isShowing() {
        return dialog != null && dialog.isShowing();
    }

    private void cleanup() {
        stopTick();
        PhoneServer.setOnQrPairedListener(null);
        PhoneServer.clearQrOtp();
        dialog = null;
        Runnable cb = onDismissCallback;
        onDismissCallback = null;
        if (cb != null) cb.run();
    }

    void dismiss() {
        stopTick();
        PhoneServer.setOnQrPairedListener(null);
        Dialog d = dialog;
        dialog = null;
        if (d != null && d.isShowing()) {
            try {
                d.dismiss();
            } catch (Throwable ignored) {
                cleanup();
            }
        } else {
            cleanup();
        }
    }

    private void startTick() {
        stopTick();
        tickRunnable = new Runnable() {
            @Override
            public void run() {
                if (dialog == null || !dialog.isShowing() || countdownTv == null) return;
                long rem = PhoneServer.getQrOtpRemainingMs();
                if (rem <= 0L) {
                    countdownTv.setText("Code expired — press Back and reopen for a new QR");
                    return;
                }
                long secs = (rem + 999L) / 1000L;
                countdownTv.setText(String.format(Locale.US, "Expires in %ds · Single-use", secs));
                main.postDelayed(this, 1000L);
            }
        };
        main.post(tickRunnable);
    }

    private void stopTick() {
        if (tickRunnable != null) {
            main.removeCallbacks(tickRunnable);
            tickRunnable = null;
        }
    }

    private static Bitmap renderQrBitmap(boolean[][] matrix, int scale, int quietZone) {
        int n = matrix.length;
        int dim = (n + quietZone * 2) * scale;
        int[] pixels = new int[dim * dim];
        java.util.Arrays.fill(pixels, Color.WHITE);
        for (int r = 0; r < n; r++) {
            for (int c = 0; c < n; c++) {
                if (!matrix[r][c]) continue;
                int y0 = (r + quietZone) * scale;
                int x0 = (c + quietZone) * scale;
                for (int dy = 0; dy < scale; dy++) {
                    int rowOff = (y0 + dy) * dim + x0;
                    for (int dx = 0; dx < scale; dx++) {
                        pixels[rowOff + dx] = Color.BLACK;
                    }
                }
            }
        }
        return Bitmap.createBitmap(pixels, dim, dim, Bitmap.Config.ARGB_8888);
    }

    @SuppressWarnings("deprecation")
    private static String localIpv4(Context ctx) {
        try {
            WifiManager wm = (WifiManager) ctx.getApplicationContext().getSystemService(Context.WIFI_SERVICE);
            if (wm != null) {
                WifiInfo info = wm.getConnectionInfo();
                if (info != null) {
                    int ip = info.getIpAddress();
                    if (ip != 0) {
                        return String.format(Locale.US, "%d.%d.%d.%d",
                                ip & 0xff, (ip >> 8) & 0xff, (ip >> 16) & 0xff, (ip >> 24) & 0xff);
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        try {
            for (NetworkInterface nif : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (!nif.isUp() || nif.isLoopback()) continue;
                for (InetAddress addr : Collections.list(nif.getInetAddresses())) {
                    if (addr instanceof Inet4Address && !addr.isLoopbackAddress()) {
                        return addr.getHostAddress();
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return "";
    }
}
