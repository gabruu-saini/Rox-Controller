package com.rox.controller;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.app.Dialog;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.ImageFormat;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.Rect;
import android.graphics.SurfaceTexture;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.hardware.camera2.CameraCaptureSession;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraDevice;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CaptureRequest;
import android.hardware.camera2.params.MeteringRectangle;
import android.hardware.camera2.params.StreamConfigurationMap;
import android.media.Image;
import android.media.ImageReader;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.SystemClock;
import android.util.Range;
import android.util.Size;
import android.view.Display;
import android.view.GestureDetector;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.ScaleGestureDetector;
import android.view.Surface;
import android.view.TextureView;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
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
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Lightweight raw Camera2 + ImageReader (YUV_420_888) + ZXing QR-only scanner dialog.
 * Zero AndroidX / CameraX dependencies (compatible with android.useAndroidX=false).
 * Includes center-crop aspect-ratio transform, pinch & pill zoom, and tap-to-focus/expose.
 */
final class QrScannerDialog {
    interface OnScanned {
        void onPairScanned(QrPairParser.ParsedPair pair);
    }

    private static final float[] ZOOM_PRESETS = {1f, 2f, 3f};
    private static final long AF_RESET_DELAY_MS = 4500L;

    private final Activity activity;
    private final UiKit.Colors colors;
    private final OnScanned callback;
    private final QRCodeReader qrReader = new QRCodeReader();
    private final Map<DecodeHintType, Object> hints;
    private final AtomicBoolean handled = new AtomicBoolean(false);

    private Dialog dialog;
    private TextureView preview;
    private FocusRingView focusRing;
    private TextView statusTv;
    private LinearLayout zoomRow;
    private final List<TextView> zoomPills = new ArrayList<>();
    private final List<Float> zoomPillValues = new ArrayList<>();

    private HandlerThread camThread;
    private Handler camHandler;
    private CameraDevice cameraDevice;
    private CameraCaptureSession captureSession;
    private CaptureRequest.Builder previewBuilder;
    private Surface previewSurface;
    private ImageReader imageReader;
    private long lastDecodeMs;

    private CameraMath.SizePx previewSize = new CameraMath.SizePx(1280, 720);
    private CameraMath.SizePx readerSize = new CameraMath.SizePx(1280, 720);
    private CameraMath.TransformSpec currentTransform = new CameraMath.TransformSpec(1f, 1f, 0f, 0f, 0);
    private CameraMath.RectI activeArrayRect = new CameraMath.RectI(0, 0, 1, 1);
    private int sensorOrientation = 90;
    private int maxAfRegions;
    private int maxAeRegions;
    private boolean supportsAeOn;
    private boolean useZoomRatioApi;
    private float minZoom = 1.0f;
    private float maxZoom = 1.0f;
    private volatile float currentZoom = 1.0f;
    private MeteringRectangle[] activeAfRegions;
    private MeteringRectangle[] activeAeRegions;
    private boolean manualFocusActive;

    private final Runnable resetAfRunnable = this::resetFocusToContinuous;

    QrScannerDialog(Activity activity, UiKit.Colors colors, OnScanned callback) {
        this.activity = activity;
        this.colors = colors;
        this.callback = callback;
        Map<DecodeHintType, Object> h = new EnumMap<>(DecodeHintType.class);
        h.put(DecodeHintType.POSSIBLE_FORMATS, Collections.singletonList(com.google.zxing.BarcodeFormat.QR_CODE));
        this.hints = h;
    }

    @SuppressLint("ClickableViewAccessibility")
    void show(Runnable onCancelled) {
        if (activity.isFinishing() || activity.isDestroyed()) return;
        Dialog d = new Dialog(activity, RoxTheme.fullscreenTheme(activity));
        d.requestWindowFeature(Window.FEATURE_NO_TITLE);
        Window w = d.getWindow();
        if (w != null) {
            RoxTheme.applyBars(w, colors);
            w.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT);
            w.setBackgroundDrawable(new ColorDrawable(colors.surface));
        }

        FrameLayout root = new FrameLayout(activity);
        root.setBackground(RoxTheme.backdrop(colors));

        preview = new TextureView(activity);
        root.addView(preview, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        // Lightweight animated ring for tap-to-focus feedback.
        focusRing = new FocusRingView(activity, colors.primary);
        root.addView(focusRing, new FrameLayout.LayoutParams(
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
        top.setBackgroundColor(colors.surface);

        TextView title = new TextView(activity);
        title.setText("Scan TV QR Code");
        title.setTextColor(colors.onSurface);
        title.setTextSize(20);
        title.setTypeface(UiKit.sansMedium());
        title.setGravity(Gravity.CENTER);
        top.addView(title, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        statusTv = new TextView(activity);
        statusTv.setText("On TV: Menu → Settings → Pair phone (QR)");
        statusTv.setTextColor(colors.onSurfaceVariant);
        statusTv.setTextSize(13);
        statusTv.setGravity(Gravity.CENTER);
        statusTv.setPadding(0, UiKit.dp(activity, 6), 0, 0);
        top.addView(statusTv, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        root.addView(top, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP));

        LinearLayout bottom = new LinearLayout(activity);
        bottom.setOrientation(LinearLayout.VERTICAL);
        bottom.setGravity(Gravity.CENTER_HORIZONTAL);
        bottom.setPadding(UiKit.dp(activity, 16), 0, UiKit.dp(activity, 16), UiKit.dp(activity, 48));

        zoomRow = new LinearLayout(activity);
        zoomRow.setOrientation(LinearLayout.HORIZONTAL);
        zoomRow.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams zrlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        zrlp.bottomMargin = UiKit.dp(activity, 14);
        bottom.addView(zoomRow, zrlp);

        TextView closeBtn = new TextView(activity);
        closeBtn.setText("Cancel");
        closeBtn.setTextColor(colors.onSurface);
        closeBtn.setTextSize(15);
        closeBtn.setMinHeight(UiKit.dp(activity, 48));
        closeBtn.setGravity(Gravity.CENTER);
        closeBtn.setBackground(UiKit.rippleOutlined(activity, colors.surface, 99, colors.outlineVariant, 1, colors.ripple));
        closeBtn.setPadding(UiKit.dp(activity, 28), UiKit.dp(activity, 12), UiKit.dp(activity, 28), UiKit.dp(activity, 12));
        closeBtn.setOnClickListener(v -> dismiss());
        bottom.addView(closeBtn, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        root.addView(bottom, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL));

        // Pinch-to-zoom + single-tap focus/expose on the preview surface.
        final ScaleGestureDetector scaleDetector = new ScaleGestureDetector(activity,
                new ScaleGestureDetector.SimpleOnScaleGestureListener() {
                    @Override
                    public boolean onScale(ScaleGestureDetector detector) {
                        if (maxZoom <= minZoom + 0.01f) return false;
                        float target = CameraMath.clampZoom(
                                currentZoom * detector.getScaleFactor(), minZoom, maxZoom);
                        if (Math.abs(target - currentZoom) >= 0.01f) {
                            setZoom(target);
                        }
                        return true;
                    }
                });
        final GestureDetector tapDetector = new GestureDetector(activity,
                new GestureDetector.SimpleOnGestureListener() {
                    @Override
                    public boolean onSingleTapConfirmed(MotionEvent e) {
                        if (!scaleDetector.isInProgress()) {
                            handleTapToFocus(e.getX(), e.getY());
                        }
                        return true;
                    }
                });
        preview.setOnTouchListener((v, ev) -> {
            scaleDetector.onTouchEvent(ev);
            tapDetector.onTouchEvent(ev);
            return true;
        });

        d.setContentView(root);
        d.setOnDismissListener(ignored -> {
            stopCamera();
            if (!handled.get()) onCancelled.run();
        });
        dialog = d;

        startThread();
        preview.setSurfaceTextureListener(new TextureView.SurfaceTextureListener() {
            @Override
            public void onSurfaceTextureAvailable(SurfaceTexture surface, int width, int height) {
                openCamera(surface, width, height);
            }

            @Override
            public void onSurfaceTextureSizeChanged(SurfaceTexture surface, int width, int height) {
                applyPreviewTransform(width, height);
            }

            @Override
            public boolean onSurfaceTextureDestroyed(SurfaceTexture surface) {
                stopCamera();
                return true;
            }

            @Override
            public void onSurfaceTextureUpdated(SurfaceTexture surface) {
            }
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

    private void rebuildZoomPills() {
        if (zoomRow == null) return;
        zoomRow.removeAllViews();
        zoomPills.clear();
        zoomPillValues.clear();
        if (maxZoom <= 1.05f) {
            zoomRow.setVisibility(View.GONE);
            return;
        }
        zoomRow.setVisibility(View.VISIBLE);
        int hPad = UiKit.dp(activity, 14);
        int vPad = UiKit.dp(activity, 7);
        int gap = UiKit.dp(activity, 8);
        for (float preset : ZOOM_PRESETS) {
            if (preset > maxZoom + 0.01f) continue;
            final float target = CameraMath.clampZoom(preset, minZoom, maxZoom);
            TextView pill = new TextView(activity);
            pill.setText(((int) preset) + "×");
            pill.setTextSize(13);
            pill.setMinHeight(UiKit.dp(activity, 48));
            pill.setMinWidth(UiKit.dp(activity, 48));
            pill.setTypeface(UiKit.sansMedium());
            pill.setGravity(Gravity.CENTER);
            pill.setPadding(hPad, vPad, hPad, vPad);
            pill.setOnClickListener(v -> setZoom(target));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            if (!zoomPills.isEmpty()) lp.leftMargin = gap;
            zoomRow.addView(pill, lp);
            zoomPills.add(pill);
            zoomPillValues.add(target);
        }
        updateZoomPillHighlight();
    }

    private void updateZoomPillHighlight() {
        if (zoomPills.isEmpty()) return;
        float z = currentZoom;
        int activeIdx = -1;
        float bestDiff = 0.25f;
        for (int i = 0; i < zoomPillValues.size(); i++) {
            float diff = Math.abs(zoomPillValues.get(i) - z);
            if (diff < bestDiff) {
                bestDiff = diff;
                activeIdx = i;
            }
        }
        for (int i = 0; i < zoomPills.size(); i++) {
            TextView pill = zoomPills.get(i);
            pill.setSelected(i == activeIdx);
            if (i == activeIdx) {
                pill.setBackground(UiKit.ripple(activity, colors.primary, 99, colors.ripple));
                pill.setTextColor(colors.onPrimary);
            } else {
                pill.setBackground(UiKit.rippleOutlined(activity, colors.surface, 99, colors.outlineVariant, 1, colors.ripple));
                pill.setTextColor(colors.onSurface);
            }
        }
    }

    private void setZoom(float zoom) {
        final float clamped = CameraMath.clampZoom(zoom, minZoom, maxZoom);
        currentZoom = clamped;
        updateZoomPillHighlight();
        Handler h = camHandler;
        if (h == null) return;
        h.post(() -> {
            CameraCaptureSession session = captureSession;
            CaptureRequest.Builder builder = previewBuilder;
            if (session == null || builder == null) return;
            try {
                applyZoomToBuilder(builder, clamped);
                session.setRepeatingRequest(builder.build(), null, camHandler);
            } catch (Throwable ignored) {
            }
        });
    }

    private void applyZoomToBuilder(CaptureRequest.Builder builder, float zoom) {
        if (useZoomRatioApi && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            builder.set(CaptureRequest.CONTROL_ZOOM_RATIO, zoom);
        } else if (activeArrayRect.width() > 1 && activeArrayRect.height() > 1) {
            CameraMath.RectI crop = CameraMath.computeZoomCropRect(activeArrayRect, zoom);
            builder.set(CaptureRequest.SCALER_CROP_REGION,
                    new Rect(crop.left, crop.top, crop.right, crop.bottom));
        }
    }

    private void handleTapToFocus(float tapX, float tapY) {
        TextureView tv = preview;
        if (tv == null || tv.getWidth() <= 0 || tv.getHeight() <= 0) return;
        if (focusRing != null) {
            focusRing.showAt(tapX, tapY);
        }
        if (maxAfRegions <= 0 && maxAeRegions <= 0) return;

        final CameraMath.RectI rect = CameraMath.mapTapToMeteringRect(
                tapX, tapY,
                tv.getWidth(), tv.getHeight(),
                currentTransform,
                sensorOrientation,
                activeArrayRect,
                currentZoom,
                CameraMath.DEFAULT_METERING_FRACTION);
        final MeteringRectangle[] regions = new MeteringRectangle[]{
                new MeteringRectangle(rect.left, rect.top, rect.width(), rect.height(),
                        MeteringRectangle.METERING_WEIGHT_MAX)
        };

        Handler h = camHandler;
        if (h == null) return;
        h.post(() -> {
            CameraCaptureSession session = captureSession;
            CameraDevice device = cameraDevice;
            CaptureRequest.Builder repeating = previewBuilder;
            Surface pSurf = previewSurface;
            ImageReader reader = imageReader;
            if (session == null || device == null || repeating == null || pSurf == null) return;
            try {
                camHandler.removeCallbacks(resetAfRunnable);
                activeAfRegions = maxAfRegions > 0 ? regions : null;
                activeAeRegions = maxAeRegions > 0 ? regions : null;
                manualFocusActive = maxAfRegions > 0;

                if (maxAfRegions > 0) {
                    repeating.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_AUTO);
                    repeating.set(CaptureRequest.CONTROL_AF_REGIONS, activeAfRegions);
                }
                if (maxAeRegions > 0) {
                    repeating.set(CaptureRequest.CONTROL_AE_REGIONS, activeAeRegions);
                }
                applyZoomToBuilder(repeating, currentZoom);
                session.setRepeatingRequest(repeating.build(), null, camHandler);

                CaptureRequest.Builder trigger = device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW);
                trigger.addTarget(pSurf);
                if (reader != null) trigger.addTarget(reader.getSurface());
                applyZoomToBuilder(trigger, currentZoom);
                if (maxAfRegions > 0) {
                    trigger.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_AUTO);
                    trigger.set(CaptureRequest.CONTROL_AF_REGIONS, activeAfRegions);
                    trigger.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_START);
                }
                if (maxAeRegions > 0) {
                    trigger.set(CaptureRequest.CONTROL_AE_REGIONS, activeAeRegions);
                    if (supportsAeOn) {
                        trigger.set(CaptureRequest.CONTROL_AE_PRECAPTURE_TRIGGER,
                                CaptureRequest.CONTROL_AE_PRECAPTURE_TRIGGER_START);
                    }
                }
                session.capture(trigger.build(), null, camHandler);

                camHandler.postDelayed(resetAfRunnable, AF_RESET_DELAY_MS);
            } catch (Throwable ignored) {
            }
        });
    }

    private void resetFocusToContinuous() {
        CameraCaptureSession session = captureSession;
        CaptureRequest.Builder repeating = previewBuilder;
        if (session == null || repeating == null || camHandler == null) return;
        try {
            if (manualFocusActive) {
                CameraDevice device = cameraDevice;
                Surface pSurf = previewSurface;
                if (device != null && pSurf != null) {
                    CaptureRequest.Builder cancel = device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW);
                    cancel.addTarget(pSurf);
                    applyZoomToBuilder(cancel, currentZoom);
                    cancel.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_CANCEL);
                    session.capture(cancel.build(), null, camHandler);
                }
            }
            manualFocusActive = false;
            activeAfRegions = null;
            activeAeRegions = null;
            repeating.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE);
            if (maxAfRegions > 0) repeating.set(CaptureRequest.CONTROL_AF_REGIONS, null);
            if (maxAeRegions > 0) repeating.set(CaptureRequest.CONTROL_AE_REGIONS, null);
            applyZoomToBuilder(repeating, currentZoom);
            session.setRepeatingRequest(repeating.build(), null, camHandler);
        } catch (Throwable ignored) {
        }
    }

    private void applyPreviewTransform(int viewW, int viewH) {
        TextureView tv = preview;
        if (tv == null || viewW <= 0 || viewH <= 0) return;
        int displayDeg = getDisplayRotationDeg();
        CameraMath.TransformSpec spec = CameraMath.computeCenterCropTransform(
                viewW, viewH,
                previewSize.width, previewSize.height,
                sensorOrientation, displayDeg);
        currentTransform = spec;
        Matrix matrix = new Matrix();
        matrix.setScale(spec.scaleX, spec.scaleY, spec.pivotX, spec.pivotY);
        if (spec.rotationDeg != 0) {
            matrix.postRotate(spec.rotationDeg, spec.pivotX, spec.pivotY);
        }
        tv.setTransform(matrix);
    }

    @SuppressWarnings("deprecation")
    private int getDisplayRotationDeg() {
        try {
            WindowManager wm = (WindowManager) activity.getSystemService(Context.WINDOW_SERVICE);
            if (wm != null) {
                Display display = wm.getDefaultDisplay();
                if (display != null) {
                    return CameraMath.displayRotationToDegrees(display.getRotation());
                }
            }
        } catch (Throwable ignored) {
        }
        return 0;
    }

    private void startThread() {
        if (camThread != null) return;
        camThread = new HandlerThread("rox-qr-cam");
        camThread.start();
        camHandler = new Handler(camThread.getLooper());
    }

    @SuppressLint("MissingPermission")
    private void openCamera(SurfaceTexture surfaceTexture, int viewW, int viewH) {
        try {
            CameraManager mgr = (CameraManager) activity.getSystemService(Context.CAMERA_SERVICE);
            if (mgr == null) {
                showStatus("Camera unavailable on this device.");
                return;
            }
            String chosenId = null;
            CameraCharacteristics chosenChars = null;
            for (String id : mgr.getCameraIdList()) {
                CameraCharacteristics ch = mgr.getCameraCharacteristics(id);
                Integer facing = ch.get(CameraCharacteristics.LENS_FACING);
                if (chosenId == null) {
                    chosenId = id;
                    chosenChars = ch;
                }
                if (facing != null && facing == CameraCharacteristics.LENS_FACING_BACK) {
                    chosenId = id;
                    chosenChars = ch;
                    break;
                }
            }
            if (chosenId == null || chosenChars == null) {
                showStatus("No camera found on this phone.");
                return;
            }

            readCameraCapabilities(chosenChars, viewW, viewH);
            surfaceTexture.setDefaultBufferSize(previewSize.width, previewSize.height);
            previewSurface = new Surface(surfaceTexture);

            imageReader = ImageReader.newInstance(
                    readerSize.width, readerSize.height, ImageFormat.YUV_420_888, 2);
            imageReader.setOnImageAvailableListener(this::onImageAvailable, camHandler);

            activity.runOnUiThread(() -> {
                applyPreviewTransform(viewW, viewH);
                rebuildZoomPills();
            });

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

    private void readCameraCapabilities(CameraCharacteristics ch, int viewW, int viewH) {
        Integer orient = ch.get(CameraCharacteristics.SENSOR_ORIENTATION);
        sensorOrientation = orient != null ? orient : 90;

        Rect active = ch.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE);
        if (active != null && active.width() > 0 && active.height() > 0) {
            activeArrayRect = new CameraMath.RectI(active.left, active.top, active.right, active.bottom);
        } else {
            activeArrayRect = new CameraMath.RectI(0, 0, 4000, 3000);
        }

        Integer afRegs = ch.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AF);
        Integer aeRegs = ch.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AE);
        maxAfRegions = afRegs != null ? afRegs : 0;
        maxAeRegions = aeRegs != null ? aeRegs : 0;

        supportsAeOn = false;
        int[] aeModes = ch.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_MODES);
        if (aeModes != null) {
            for (int mode : aeModes) {
                if (mode == CameraCharacteristics.CONTROL_AE_MODE_ON) {
                    supportsAeOn = true;
                    break;
                }
            }
        }

        useZoomRatioApi = false;
        minZoom = 1.0f;
        maxZoom = 1.0f;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Range<Float> range = ch.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE);
            if (range != null && range.getUpper() != null && range.getLower() != null) {
                useZoomRatioApi = true;
                minZoom = Math.max(1.0f, range.getLower());
                maxZoom = CameraMath.computeMaxUiZoom(range.getUpper());
            }
        }
        if (!useZoomRatioApi) {
            Float hwMax = ch.get(CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM);
            if (hwMax != null) {
                maxZoom = CameraMath.computeMaxUiZoom(hwMax);
            }
        }
        currentZoom = CameraMath.clampZoom(1.0f, minZoom, maxZoom);

        StreamConfigurationMap map = ch.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
        if (map != null) {
            int displayDeg = getDisplayRotationDeg();
            previewSize = CameraMath.pickPreviewSize(
                    toSizePx(map.getOutputSizes(SurfaceTexture.class)),
                    viewW, viewH, sensorOrientation, displayDeg);
            readerSize = CameraMath.pickReaderSize(
                    toSizePx(map.getOutputSizes(ImageFormat.YUV_420_888)),
                    previewSize);
        } else {
            previewSize = new CameraMath.SizePx(1280, 720);
            readerSize = new CameraMath.SizePx(1280, 720);
        }
    }

    private static CameraMath.SizePx[] toSizePx(Size[] sizes) {
        if (sizes == null || sizes.length == 0) return new CameraMath.SizePx[0];
        CameraMath.SizePx[] out = new CameraMath.SizePx[sizes.length];
        for (int i = 0; i < sizes.length; i++) {
            out[i] = new CameraMath.SizePx(sizes[i].getWidth(), sizes[i].getHeight());
        }
        return out;
    }

    private void createSession(CameraDevice camera, Surface pSurface, Surface rSurface) {
        try {
            final CaptureRequest.Builder req = camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW);
            req.addTarget(pSurface);
            req.addTarget(rSurface);
            req.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE);
            applyZoomToBuilder(req, currentZoom);
            previewBuilder = req;
            camera.createCaptureSession(Arrays.asList(pSurface, rSurface),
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

    private void stopCamera() {
        Handler h = camHandler;
        if (h != null) {
            h.removeCallbacks(resetAfRunnable);
        }
        manualFocusActive = false;
        activeAfRegions = null;
        activeAeRegions = null;
        previewBuilder = null;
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
            if (previewSurface != null) {
                previewSurface.release();
                previewSurface = null;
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

    /** Lightweight zero-blur tap-to-focus ring with a 1.2s fade-out. */
    private static final class FocusRingView extends View {
        private static final long DURATION_MS = 1200L;
        private static final long SCALE_DURATION_MS = 180L;

        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final float baseRadiusPx;
        private float tapX;
        private float tapY;
        private long startMs;
        private boolean active;

        FocusRingView(Context ctx, int color) {
            super(ctx);
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(UiKit.dp(ctx, 2));
            paint.setColor(color);
            baseRadiusPx = UiKit.dp(ctx, 28);
            setClickable(false);
            setFocusable(false);
            setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
        }

        void showAt(float x, float y) {
            tapX = x;
            tapY = y;
            startMs = SystemClock.uptimeMillis();
            active = true;
            invalidate();
        }

        @Override
        protected void onDraw(Canvas canvas) {
            if (!active) return;
            long elapsed = SystemClock.uptimeMillis() - startMs;
            if (elapsed >= DURATION_MS) {
                active = false;
                return;
            }
            float scaleT = Math.min(1f, elapsed / (float) SCALE_DURATION_MS);
            float scale = 1.28f - 0.28f * scaleT;
            float alphaT = elapsed <= 500L ? 1f : Math.max(0f, 1f - (elapsed - 500L) / (float) (DURATION_MS - 500L));
            paint.setAlpha(Math.round(alphaT * 255f));
            canvas.drawCircle(tapX, tapY, baseRadiusPx * scale, paint);
            postInvalidateOnAnimation();
        }
    }
}
