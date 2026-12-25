package com.rox.controller;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.app.Dialog;
import android.content.Context;
import android.graphics.Color;
import android.graphics.ImageFormat;
import android.graphics.SurfaceTexture;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.hardware.camera2.CameraCaptureSession;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraDevice;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CaptureRequest;
import android.hardware.camera2.params.StreamConfigurationMap;
import android.media.Image;
import android.media.ImageReader;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.SystemClock;
import android.util.Size;
import android.view.Gravity;
import android.view.Surface;
import android.view.TextureView;
import android.view.ViewGroup;
import android.view.Window;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import com.google.zxing.BinaryBitmap;
import com.google.zxing.DecodeHintType;
import com.google.zxing.PlanarYUVLuminanceSource;
import com.google.zxing.Result;
import com.google.zxing.common.HybridBinarizer;
import com.google.zxing.qrcode.QRCodeReader;

import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.Collections;
import java.util.EnumMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Lightweight raw Camera2 + ImageReader (YUV_420_888) + ZXing QR-only scanner dialog.
 * Zero AndroidX / CameraX dependencies (compatible with android.useAndroidX=false).
 */
final class QrScannerDialog {
    interface OnScanned {
        void onPairScanned(QrPairParser.ParsedPair pair);
    }

    private final Activity activity;
    private final UiKit.Colors colors;
    private final OnScanned callback;
    private final QRCodeReader qrReader = new QRCodeReader();
    private final Map<DecodeHintType, Object> hints;
    private final AtomicBoolean handled = new AtomicBoolean(false);

    private Dialog dialog;
    private TextureView preview;
    private TextView statusTv;
    private HandlerThread camThread;
    private Handler camHandler;
    private CameraDevice cameraDevice;
    private CameraCaptureSession captureSession;
    private ImageReader imageReader;
    private long lastDecodeMs;

    QrScannerDialog(Activity activity, UiKit.Colors colors, OnScanned callback) {
        this.activity = activity;
        this.colors = colors;
        this.callback = callback;
        Map<DecodeHintType, Object> h = new EnumMap<>(DecodeHintType.class);
        h.put(DecodeHintType.POSSIBLE_FORMATS, Collections.singletonList(com.google.zxing.BarcodeFormat.QR_CODE));
        this.hints = h;
    }

    void show() {
        if (activity.isFinishing() || activity.isDestroyed()) return;
        Dialog d = new Dialog(activity, android.R.style.Theme_DeviceDefault_NoActionBar);
        d.requestWindowFeature(Window.FEATURE_NO_TITLE);
        Window w = d.getWindow();
        if (w != null) {
            w.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT);
            w.setBackgroundDrawable(new ColorDrawable(Color.BLACK));
        }

        FrameLayout root = new FrameLayout(activity);
        root.setBackgroundColor(Color.BLACK);

        preview = new TextureView(activity);
        root.addView(preview, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        // Subtle centered viewfinder frame
        FrameLayout frame = new FrameLayout(activity);
        GradientDrawable border = new GradientDrawable();
        border.setColor(Color.TRANSPARENT);
        border.setCornerRadius(UiKit.dp(activity, 20));
        border.setStroke(UiKit.dp(activity, 3), colors.primary);
        frame.setBackground(border);
        int boxPx = UiKit.dp(activity, 240);
        root.addView(frame, new FrameLayout.LayoutParams(boxPx, boxPx, Gravity.CENTER));

        LinearLayout top = new LinearLayout(activity);
        top.setOrientation(LinearLayout.VERTICAL);
        top.setGravity(Gravity.CENTER_HORIZONTAL);
        top.setPadding(UiKit.dp(activity, 20), UiKit.dp(activity, 56), UiKit.dp(activity, 20), UiKit.dp(activity, 16));
        top.setBackgroundColor(0x88000000);
        TextView title = new TextView(activity);
        title.setText("Scan TV QR Code");
        title.setTextColor(Color.WHITE);
        title.setTextSize(20);
        title.setTypeface(UiKit.sansMedium());
        top.addView(title);
        statusTv = new TextView(activity);
        statusTv.setText("On TV: Menu → Settings → Pair phone (QR)");
        statusTv.setTextColor(0xCCFFFFFF);
        statusTv.setTextSize(13);
        statusTv.setGravity(Gravity.CENTER);
        statusTv.setPadding(0, UiKit.dp(activity, 6), 0, 0);
        top.addView(statusTv);
        root.addView(top, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP));

        TextView closeBtn = new TextView(activity);
        closeBtn.setText("Cancel");
        closeBtn.setTextColor(Color.WHITE);
        closeBtn.setTextSize(15);
        closeBtn.setGravity(Gravity.CENTER);
        closeBtn.setBackground(UiKit.outlined(activity, 0xCC1E1E24, 99, 0x44FFFFFF, 1));
        closeBtn.setPadding(UiKit.dp(activity, 28), UiKit.dp(activity, 12), UiKit.dp(activity, 28), UiKit.dp(activity, 12));
        closeBtn.setOnClickListener(v -> dismiss());
        FrameLayout.LayoutParams clp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL);
        clp.bottomMargin = UiKit.dp(activity, 48);
        root.addView(closeBtn, clp);

        d.setContentView(root);
        d.setOnDismissListener(ignored -> stopCamera());
        dialog = d;

        startThread();
        preview.setSurfaceTextureListener(new TextureView.SurfaceTextureListener() {
            @Override
            public void onSurfaceTextureAvailable(SurfaceTexture surface, int width, int height) {
                openCamera(surface);
            }
            @Override public void onSurfaceTextureSizeChanged(SurfaceTexture surface, int width, int height) {}
            @Override public boolean onSurfaceTextureDestroyed(SurfaceTexture surface) {
                stopCamera();
                return true;
            }
            @Override public void onSurfaceTextureUpdated(SurfaceTexture surface) {}
        });

        d.show();
    }

    void dismiss() {
        stopCamera();
        Dialog d = dialog;
        dialog = null;
        if (d != null && d.isShowing()) {
            try {
                d.dismiss();
            } catch (Throwable ignored) {
            }
        }
    }

    private void startThread() {
        if (camThread != null) return;
        camThread = new HandlerThread("rox-qr-cam");
        camThread.start();
        camHandler = new Handler(camThread.getLooper());
    }

    @SuppressLint("MissingPermission")
    private void openCamera(SurfaceTexture surfaceTexture) {
        try {
            CameraManager mgr = (CameraManager) activity.getSystemService(Context.CAMERA_SERVICE);
            if (mgr == null) {
                showStatus("Camera unavailable on this device.");
                return;
            }
            String chosenId = null;
            Size chosenSize = new Size(640, 480);
            for (String id : mgr.getCameraIdList()) {
                CameraCharacteristics ch = mgr.getCameraCharacteristics(id);
                Integer facing = ch.get(CameraCharacteristics.LENS_FACING);
                if (chosenId == null) chosenId = id;
                if (facing != null && facing == CameraCharacteristics.LENS_FACING_BACK) {
                    chosenId = id;
                    StreamConfigurationMap map = ch.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
                    if (map != null) {
                        chosenSize = pickPreviewSize(map.getOutputSizes(ImageFormat.YUV_420_888));
                    }
                    break;
                }
            }
            if (chosenId == null) {
                showStatus("No camera found on this phone.");
                return;
            }
            final Size size = chosenSize;
            surfaceTexture.setDefaultBufferSize(size.getWidth(), size.getHeight());
            Surface previewSurface = new Surface(surfaceTexture);

            imageReader = ImageReader.newInstance(size.getWidth(), size.getHeight(), ImageFormat.YUV_420_888, 2);
            imageReader.setOnImageAvailableListener(this::onImageAvailable, camHandler);

            mgr.openCamera(chosenId, new CameraDevice.StateCallback() {
                @Override
                public void onOpened(CameraDevice camera) {
                    if (handled.get() || dialog == null || !dialog.isShowing()) {
                        camera.close();
                        return;
                    }
                    cameraDevice = camera;
                    createSession(camera, previewSurface, imageReader.getSurface());
                }

                @Override
                public void onDisconnected(CameraDevice camera) {
                    camera.close();
                    cameraDevice = null;
                }

                @Override
                public void onError(CameraDevice camera, int error) {
                    camera.close();
                    cameraDevice = null;
                    showStatus("Couldn't open camera (error " + error + ").");
                }
            }, camHandler);
        } catch (Throwable t) {
            showStatus("Camera permission required to scan QR.");
        }
    }

    private void createSession(CameraDevice camera, Surface previewSurface, Surface readerSurface) {
        try {
            final CaptureRequest.Builder req = camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW);
            req.addTarget(previewSurface);
            req.addTarget(readerSurface);
            req.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE);
            camera.createCaptureSession(Arrays.asList(previewSurface, readerSurface),
                    new CameraCaptureSession.StateCallback() {
                        @Override
                        public void onConfigured(CameraCaptureSession session) {
                            captureSession = session;
                            try {
                                session.setRepeatingRequest(req.build(), null, camHandler);
                            } catch (Throwable ignored) {
                            }
                        }

                        @Override
                        public void onConfigureFailed(CameraCaptureSession session) {
                            showStatus("Camera preview failed to start.");
                        }
                    }, camHandler);
        } catch (Throwable t) {
            showStatus("Camera setup failed.");
        }
    }

    private void onImageAvailable(ImageReader reader) {
        Image img = null;
        try {
            img = reader.acquireLatestImage();
            if (img == null || handled.get()) return;
            long now = SystemClock.elapsedRealtime();
            if (now - lastDecodeMs < 180L) return; // ~5 fps decode cap
            lastDecodeMs = now;

            Image.Plane yPlane = img.getPlanes()[0];
            ByteBuffer buf = yPlane.getBuffer();
            int w = img.getWidth();
            int h = img.getHeight();
            int rowStride = yPlane.getRowStride();
            byte[] yData = new byte[w * h];
            if (rowStride == w) {
                buf.get(yData, 0, Math.min(buf.remaining(), yData.length));
            } else {
                for (int r = 0; r < h; r++) {
                    buf.position(r * rowStride);
                    buf.get(yData, r * w, w);
                }
            }

            PlanarYUVLuminanceSource src = new PlanarYUVLuminanceSource(
                    yData, w, h, 0, 0, w, h, false);
            BinaryBitmap bitmap = new BinaryBitmap(new HybridBinarizer(src));
            Result res = qrReader.decode(bitmap, hints);
            String txt = res != null ? res.getText() : null;
            QrPairParser.ParsedPair parsed = QrPairParser.parse(txt);
            if (parsed != null && handled.compareAndSet(false, true)) {
                activity.runOnUiThread(() -> {
                    dismiss();
                    if (callback != null) callback.onPairScanned(parsed);
                });
            } else if (txt != null && !txt.isEmpty()) {
                showStatus("Not a Rox TV QR code — try again.");
            }
        } catch (Throwable ignored) {
            // Frame had no QR code; continue scanning silently.
        } finally {
            if (img != null) {
                try { img.close(); } catch (Throwable ignored) {}
            }
            qrReader.reset();
        }
    }

    private void showStatus(String msg) {
        activity.runOnUiThread(() -> {
            if (statusTv != null) statusTv.setText(msg);
        });
    }

    private static Size pickPreviewSize(Size[] sizes) {
        if (sizes == null || sizes.length == 0) return new Size(640, 480);
        Size best = sizes[0];
        int bestDiff = Integer.MAX_VALUE;
        for (Size s : sizes) {
            int pixels = s.getWidth() * s.getHeight();
            if (s.getWidth() >= 640 && s.getWidth() <= 1280) {
                int diff = Math.abs(pixels - (960 * 720));
                if (diff < bestDiff) {
                    bestDiff = diff;
                    best = s;
                }
            }
        }
        return best;
    }

    private void stopCamera() {
        try {
            if (captureSession != null) {
                captureSession.close();
                captureSession = null;
            }
        } catch (Throwable ignored) {}
        try {
            if (cameraDevice != null) {
                cameraDevice.close();
                cameraDevice = null;
            }
        } catch (Throwable ignored) {}
        try {
            if (imageReader != null) {
                imageReader.close();
                imageReader = null;
            }
        } catch (Throwable ignored) {}
        if (camThread != null) {
            camThread.quitSafely();
            camThread = null;
            camHandler = null;
        }
    }
}
