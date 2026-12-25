package com.rox.controller;

import java.util.Objects;

/**
 * Pure-Java Camera2 math helpers (zero Android imports) for the QR scanner:
 * - Optimal preview & ImageReader size selection
 * - Zero-distortion center-crop TextureView transform (all display rotations)
 * - Zoom clamping & SCALER_CROP_REGION rect math
 * - Tap-to-focus/expose mapping from TextureView coords into active sensor array coords
 */
final class CameraMath {
    static final float MAX_UI_ZOOM = 5.0f;
    static final float DEFAULT_METERING_FRACTION = 0.12f;

    private CameraMath() {
    }

    static final class SizePx {
        final int width;
        final int height;

        SizePx(int width, int height) {
            this.width = width;
            this.height = height;
        }

        int pixels() {
            return width * height;
        }

        double aspect() {
            return height == 0 ? 1.0 : (double) width / (double) height;
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) return true;
            if (!(o instanceof SizePx)) return false;
            SizePx other = (SizePx) o;
            return width == other.width && height == other.height;
        }

        @Override
        public int hashCode() {
            return Objects.hash(width, height);
        }

        @Override
        public String toString() {
            return width + "x" + height;
        }
    }

    static final class RectI {
        final int left;
        final int top;
        final int right;
        final int bottom;

        RectI(int left, int top, int right, int bottom) {
            this.left = left;
            this.top = top;
            this.right = right;
            this.bottom = bottom;
        }

        int width() {
            return Math.max(0, right - left);
        }

        int height() {
            return Math.max(0, bottom - top);
        }

        int centerX() {
            return left + width() / 2;
        }

        int centerY() {
            return top + height() / 2;
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) return true;
            if (!(o instanceof RectI)) return false;
            RectI r = (RectI) o;
            return left == r.left && top == r.top && right == r.right && bottom == r.bottom;
        }

        @Override
        public int hashCode() {
            return Objects.hash(left, top, right, bottom);
        }

        @Override
        public String toString() {
            return "[" + left + "," + top + "," + right + "," + bottom + "]";
        }
    }

    static final class TransformSpec {
        final float scaleX;
        final float scaleY;
        final float pivotX;
        final float pivotY;
        final int rotationDeg;

        TransformSpec(float scaleX, float scaleY, float pivotX, float pivotY, int rotationDeg) {
            this.scaleX = scaleX;
            this.scaleY = scaleY;
            this.pivotX = pivotX;
            this.pivotY = pivotY;
            this.rotationDeg = rotationDeg;
        }
    }

    static SizePx pickPreviewSize(SizePx[] sizes, int viewW, int viewH,
                                  int sensorOrientation, int displayRotationDeg) {
        if (sizes == null || sizes.length == 0) {
            return new SizePx(1280, 720);
        }
        int rel = normalizeDeg(sensorOrientation - displayRotationDeg);
        boolean swap = (rel == 90 || rel == 270);
        double targetAspect;
        if (viewW > 0 && viewH > 0) {
            int effViewW = swap ? viewH : viewW;
            int effViewH = swap ? viewW : viewH;
            targetAspect = (double) effViewW / (double) effViewH;
        } else {
            targetAspect = 16.0 / 9.0;
        }
        return selectSize(sizes, targetAspect, 1280, 1920, 1920 * 1080, false);
    }

    static SizePx pickReaderSize(SizePx[] sizes, SizePx previewSize) {
        if (sizes == null || sizes.length == 0) {
            return previewSize != null ? previewSize : new SizePx(1280, 720);
        }
        double targetAspect = (previewSize != null && previewSize.height > 0)
                ? previewSize.aspect()
                : (16.0 / 9.0);
        return selectSize(sizes, targetAspect, 1280, 1920, 1920 * 1080, true);
    }

    private static SizePx selectSize(SizePx[] sizes, double targetAspect,
                                     int minLongSide, int maxLongSide,
                                     int targetPixels, boolean strictAspectFirst) {
        SizePx best = null;
        double bestScore = Double.MAX_VALUE;
        for (SizePx s : sizes) {
            if (s == null || s.width <= 0 || s.height <= 0) continue;
            int longSide = Math.max(s.width, s.height);
            int shortSide = Math.min(s.width, s.height);
            if (longSide < minLongSide || longSide > maxLongSide || shortSide < 720) continue;
            double aspectDiff = Math.abs(s.aspect() - targetAspect);
            double pixelDiff = Math.abs(s.pixels() - targetPixels) / (double) targetPixels;
            double score = strictAspectFirst
                    ? (aspectDiff <= 0.03 ? pixelDiff : 10.0 + aspectDiff * 5.0 + pixelDiff)
                    : (aspectDiff * 4.0 + pixelDiff * 0.5);
            if (score < bestScore) {
                bestScore = score;
                best = s;
            }
        }
        if (best != null) return best;

        // Fallback: allow anything between 640 and 1920 long side.
        for (SizePx s : sizes) {
            if (s == null || s.width <= 0 || s.height <= 0) continue;
            int longSide = Math.max(s.width, s.height);
            if (longSide < 640 || longSide > 1920) continue;
            double aspectDiff = Math.abs(s.aspect() - targetAspect);
            double pixelDiff = Math.abs(s.pixels() - (1280 * 720)) / (double) (1280 * 720);
            double score = aspectDiff * 4.0 + pixelDiff * 0.5;
            if (score < bestScore) {
                bestScore = score;
                best = s;
            }
        }
        if (best != null) return best;

        // Last resort: closest pixel count to 1280x720.
        best = sizes[0];
        long minDiff = Long.MAX_VALUE;
        for (SizePx s : sizes) {
            if (s == null || s.width <= 0 || s.height <= 0) continue;
            long diff = Math.abs((long) s.pixels() - (1280L * 720L));
            if (diff < minDiff) {
                minDiff = diff;
                best = s;
            }
        }
        return best;
    }

    /**
     * Computes a center-crop TextureView transform that eliminates aspect-ratio distortion.
     * In TextureView's default identity transform, normalized buffer coordinates stretch across
     * [0..viewW, 0..viewH] (with the sensor oriented for natural portrait display).
     * Applying scale(scaleX, scaleY) around (cx, cy) followed by rotate(rotationDeg) around (cx, cy)
     * yields uniform center-crop scaling across all 4 display rotations.
     */
    static TransformSpec computeCenterCropTransform(int viewW, int viewH, int bufW, int bufH,
                                                    int sensorOrientation, int displayRotationDeg) {
        if (viewW <= 0 || viewH <= 0 || bufW <= 0 || bufH <= 0) {
            return new TransformSpec(1f, 1f, 0f, 0f, 0);
        }
        float cx = viewW / 2f;
        float cy = viewH / 2f;
        int rot = normalizeDeg(displayRotationDeg);
        boolean sensorSwaps = (normalizeDeg(sensorOrientation) == 90 || normalizeDeg(sensorOrientation) == 270);

        if (rot == 90 || rot == 270) {
            int rotDeg = (rot == 90) ? -90 : 90;
            // After rotating ±90° around (cx, cy), X spans screen height and Y spans screen width.
            float uprightW = sensorSwaps ? bufW : bufH;
            float uprightH = sensorSwaps ? bufH : bufW;
            float uniformScale = Math.max(viewW / uprightW, viewH / uprightH);
            float scaleX = (uprightH * uniformScale) / viewW;
            float scaleY = (uprightW * uniformScale) / viewH;
            return new TransformSpec(scaleX, scaleY, cx, cy, rotDeg);
        }

        int rotDeg = (rot == 180) ? 180 : 0;
        float effW = sensorSwaps ? bufH : bufW;
        float effH = sensorSwaps ? bufW : bufH;
        float uniformScale = Math.max(viewW / effW, viewH / effH);
        float scaleX = (effW * uniformScale) / viewW;
        float scaleY = (effH * uniformScale) / viewH;
        return new TransformSpec(scaleX, scaleY, cx, cy, rotDeg);
    }

    static float computeMaxUiZoom(float hardwareMaxZoom) {
        if (!Float.isFinite(hardwareMaxZoom) || hardwareMaxZoom < 1.0f) {
            return 1.0f;
        }
        return Math.min(hardwareMaxZoom, MAX_UI_ZOOM);
    }

    static float clampZoom(float requested, float minZoom, float maxZoom) {
        float effMin = (!Float.isFinite(minZoom) || minZoom < 1.0f) ? 1.0f : minZoom;
        float effMax = computeMaxUiZoom(maxZoom);
        if (effMax < effMin) effMax = effMin;
        if (!Float.isFinite(requested)) return effMin;
        return Math.max(effMin, Math.min(effMax, requested));
    }

    static RectI computeZoomCropRect(RectI activeArray, float zoomRatio) {
        if (activeArray == null || activeArray.width() <= 0 || activeArray.height() <= 0) {
            return new RectI(0, 0, 1, 1);
        }
        float z = (!Float.isFinite(zoomRatio) || zoomRatio < 1.0f) ? 1.0f : zoomRatio;
        int fullW = activeArray.width();
        int fullH = activeArray.height();
        int cropW = Math.max(1, Math.min(fullW, Math.round(fullW / z)));
        int cropH = Math.max(1, Math.min(fullH, Math.round(fullH / z)));
        int left = activeArray.left + (fullW - cropW) / 2;
        int top = activeArray.top + (fullH - cropH) / 2;
        return new RectI(left, top, left + cropW, top + cropH);
    }

    /**
     * Maps a single tap in TextureView pixel coordinates into a clamped sensor-array
     * metering rectangle (~12% of the visible zoomed crop region) for AF/AE metering.
     */
    static RectI mapTapToMeteringRect(float tapX, float tapY, int viewW, int viewH,
                                      TransformSpec transform, int sensorOrientation,
                                      RectI activeArray, float zoomRatio, float meteringFraction) {
        if (activeArray == null || activeArray.width() <= 0 || activeArray.height() <= 0) {
            return new RectI(0, 0, 1, 1);
        }
        if (viewW <= 0 || viewH <= 0 || transform == null) {
            return computeZoomCropRect(activeArray, zoomRatio);
        }

        // Invert M = T(cx,cy) * R(rotDeg) * S(sx,sy) * T(-cx,-cy)
        float dx = tapX - transform.pivotX;
        float dy = tapY - transform.pivotY;
        float rx;
        float ry;
        int rot = normalizeDeg(transform.rotationDeg);
        if (rot == 90) {
            // Inverse of +90° CW is -90°: (x, y) -> (y, -x)
            rx = dy;
            ry = -dx;
        } else if (rot == 270) {
            // Inverse of -90° is +90°: (x, y) -> (-y, x)
            rx = -dy;
            ry = dx;
        } else if (rot == 180) {
            rx = -dx;
            ry = -dy;
        } else {
            rx = dx;
            ry = dy;
        }
        float sx = Math.abs(transform.scaleX) < 1e-4f ? 1f : transform.scaleX;
        float sy = Math.abs(transform.scaleY) < 1e-4f ? 1f : transform.scaleY;
        float nx = clamp01((rx / sx + transform.pivotX) / viewW);
        float ny = clamp01((ry / sy + transform.pivotY) / viewH);

        // Rotate normalized display point into normalized back-camera sensor coordinates.
        float snx;
        float sny;
        switch (normalizeDeg(sensorOrientation)) {
            case 90:
                snx = ny;
                sny = 1f - nx;
                break;
            case 180:
                snx = 1f - nx;
                sny = 1f - ny;
                break;
            case 270:
                snx = 1f - ny;
                sny = nx;
                break;
            default:
                snx = nx;
                sny = ny;
                break;
        }

        RectI crop = computeZoomCropRect(activeArray, zoomRatio);
        int cx = crop.left + Math.round(snx * crop.width());
        int cy = crop.top + Math.round(sny * crop.height());

        float frac = (Float.isFinite(meteringFraction) && meteringFraction > 0f)
                ? Math.min(0.5f, meteringFraction)
                : DEFAULT_METERING_FRACTION;
        int boxSide = Math.max(2, Math.round(Math.min(crop.width(), crop.height()) * frac));
        int half = boxSide / 2;

        int left = Math.max(activeArray.left, cx - half);
        int top = Math.max(activeArray.top, cy - half);
        int right = Math.min(activeArray.right, left + boxSide);
        int bottom = Math.min(activeArray.bottom, top + boxSide);
        // Re-adjust left/top if clamped against right/bottom edge to preserve box size when possible.
        if (right - left < boxSide && activeArray.width() >= boxSide) {
            left = right - boxSide;
        }
        if (bottom - top < boxSide && activeArray.height() >= boxSide) {
            top = bottom - boxSide;
        }
        left = Math.max(activeArray.left, left);
        top = Math.max(activeArray.top, top);
        right = Math.max(left + 1, Math.min(activeArray.right, right));
        bottom = Math.max(top + 1, Math.min(activeArray.bottom, bottom));
        return new RectI(left, top, right, bottom);
    }

    static int displayRotationToDegrees(int surfaceRotation) {
        switch (surfaceRotation) {
            case 1: return 90;
            case 2: return 180;
            case 3: return 270;
            default: return 0;
        }
    }

    static int normalizeDeg(int deg) {
        int m = deg % 360;
        return m < 0 ? m + 360 : m;
    }

    private static float clamp01(float v) {
        if (!Float.isFinite(v)) return 0.5f;
        return Math.max(0f, Math.min(1f, v));
    }
}
