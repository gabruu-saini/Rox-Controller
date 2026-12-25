package com.rox.controller;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

public class CameraMathTest {

    @Test
    public void picksSharpAspectMatchedPreviewAndReaderSizes() {
        CameraMath.SizePx[] previewCandidates = {
                new CameraMath.SizePx(3840, 2160),
                new CameraMath.SizePx(1920, 1080),
                new CameraMath.SizePx(1440, 1080),
                new CameraMath.SizePx(1280, 720),
                new CameraMath.SizePx(960, 720),
                new CameraMath.SizePx(640, 480)
        };
        CameraMath.SizePx preview = CameraMath.pickPreviewSize(previewCandidates, 1080, 2400, 90, 0);
        assertEquals(new CameraMath.SizePx(1920, 1080), preview);

        CameraMath.SizePx[] readerCandidates = {
                new CameraMath.SizePx(4000, 3000),
                new CameraMath.SizePx(1920, 1080),
                new CameraMath.SizePx(1280, 960),
                new CameraMath.SizePx(1280, 720),
                new CameraMath.SizePx(640, 480)
        };
        CameraMath.SizePx reader = CameraMath.pickReaderSize(readerCandidates, preview);
        assertEquals(new CameraMath.SizePx(1920, 1080), reader);
        assertEquals(preview.aspect(), reader.aspect(), 0.01);
    }

    @Test
    public void centerCropTransformHasZeroDistortionFor4x3And16x9In20x9Portrait() {
        // 16:9 camera buffer inside 1080x2400 (20:9) portrait view
        CameraMath.TransformSpec t169 = CameraMath.computeCenterCropTransform(
                1080, 2400, 1920, 1080, 90, 0);
        assertEquals(0, t169.rotationDeg);
        assertEquals(1.25f, t169.scaleX, 0.001f);
        assertEquals(1.0f, t169.scaleY, 0.001f);
        float renderedAspect169 = (1080f * t169.scaleX) / (2400f * t169.scaleY);
        assertEquals(1080f / 1920f, renderedAspect169, 0.001f);

        // 4:3 camera buffer inside 1080x2400 (20:9) portrait view
        CameraMath.TransformSpec t43 = CameraMath.computeCenterCropTransform(
                1080, 2400, 1280, 960, 90, 0);
        assertEquals(0, t43.rotationDeg);
        assertEquals(1.0f, t43.scaleY, 0.001f);
        float renderedAspect43 = (1080f * t43.scaleX) / (2400f * t43.scaleY);
        assertEquals(960f / 1280f, renderedAspect43, 0.001f);
    }

    @Test
    public void centerCropTransformHandlesLandscapeRotation() {
        CameraMath.TransformSpec t90 = CameraMath.computeCenterCropTransform(
                2400, 1080, 1920, 1080, 90, 90);
        assertEquals(-90, t90.rotationDeg);
        // After -90 deg rotation, X becomes screen height (1350) and Y becomes screen width (2400).
        float screenW = 1080f * t90.scaleY;
        float screenH = 2400f * t90.scaleX;
        assertEquals(2400f, screenW, 0.5f);
        assertEquals(1350f, screenH, 0.5f);
        assertEquals(1920f / 1080f, screenW / screenH, 0.001f);
    }

    @Test
    public void zoomClampingAndCropRectMath() {
        assertEquals(5.0f, CameraMath.computeMaxUiZoom(10.0f), 0.001f);
        assertEquals(3.2f, CameraMath.computeMaxUiZoom(3.2f), 0.001f);
        assertEquals(1.0f, CameraMath.clampZoom(0.2f, 1.0f, 8.0f), 0.001f);
        assertEquals(2.0f, CameraMath.clampZoom(2.0f, 1.0f, 8.0f), 0.001f);
        assertEquals(3.0f, CameraMath.clampZoom(3.0f, 1.0f, 8.0f), 0.001f);
        assertEquals(5.0f, CameraMath.clampZoom(9.0f, 1.0f, 8.0f), 0.001f);
        assertEquals(1.0f, CameraMath.clampZoom(Float.NaN, 1.0f, 4.0f), 0.001f);

        CameraMath.RectI active = new CameraMath.RectI(0, 0, 4000, 3000);
        assertEquals(active, CameraMath.computeZoomCropRect(active, 1.0f));
        assertEquals(new CameraMath.RectI(1000, 750, 3000, 2250), CameraMath.computeZoomCropRect(active, 2.0f));
        assertEquals(new CameraMath.RectI(1333, 1000, 2666, 2000), CameraMath.computeZoomCropRect(active, 3.0f));
    }

    @Test
    public void tapToMeteringRectMapsCenterCornersAndZoomSafely() {
        CameraMath.RectI active = new CameraMath.RectI(0, 0, 4000, 3000);
        CameraMath.TransformSpec t = CameraMath.computeCenterCropTransform(
                1080, 2400, 1920, 1080, 90, 0);

        // Center tap at 1x
        CameraMath.RectI center1x = CameraMath.mapTapToMeteringRect(
                540f, 1200f, 1080, 2400, t, 90, active, 1.0f, 0.12f);
        assertEquals(2000, center1x.centerX());
        assertEquals(1500, center1x.centerY());
        assertEquals(360, center1x.width());
        assertEquals(360, center1x.height());

        // Center tap at 2x stays centered with smaller visible-relative box
        CameraMath.RectI center2x = CameraMath.mapTapToMeteringRect(
                540f, 1200f, 1080, 2400, t, 90, active, 2.0f, 0.12f);
        assertEquals(2000, center2x.centerX());
        assertEquals(1500, center2x.centerY());
        assertEquals(180, center2x.width());

        // Top-right corner tap maps toward sensor (0, 0) region and stays strictly clamped inside active array
        CameraMath.RectI topRight = CameraMath.mapTapToMeteringRect(
                1080f, 0f, 1080, 2400, t, 90, active, 1.0f, 0.12f);
        assertTrue(topRight.left >= active.left && topRight.top >= active.top);
        assertTrue(topRight.right <= active.right && topRight.bottom <= active.bottom);
        assertTrue(topRight.centerX() < 500);
        assertTrue(topRight.centerY() < 500);

        // Bottom-left corner tap maps toward sensor (max, max) region and stays strictly clamped
        CameraMath.RectI bottomLeft = CameraMath.mapTapToMeteringRect(
                0f, 2400f, 1080, 2400, t, 90, active, 1.0f, 0.12f);
        assertTrue(bottomLeft.left >= active.left && bottomLeft.top >= active.top);
        assertTrue(bottomLeft.right <= active.right && bottomLeft.bottom <= active.bottom);
        assertTrue(bottomLeft.centerX() > 3500);
        assertTrue(bottomLeft.centerY() > 2500);

        // Out-of-bounds zoomed tap remains cleanly inside active sensor bounds
        CameraMath.RectI clamped = CameraMath.mapTapToMeteringRect(
                -500f, 9999f, 1080, 2400, t, 90, active, 3.0f, 0.15f);
        assertTrue(clamped.left >= active.left && clamped.top >= active.top);
        assertTrue(clamped.right <= active.right && clamped.bottom <= active.bottom);
        assertTrue(clamped.width() > 0 && clamped.height() > 0);
    }
}
