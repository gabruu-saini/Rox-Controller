package com.rox.controller.tv;

import java.io.File;
import java.util.ArrayList;
import java.util.List;

/** Built-in scenes are procedural, never files in the user's editable album. */
final class WallpaperPlaylist {
    enum Scene { ALPINE, DUNES, COAST, ROX }

    static final Scene[] STOCK_SCENES = {Scene.ALPINE, Scene.DUNES, Scene.COAST};

    static List<Object> build(String mode, List<File> photos) {
        List<Object> result = new ArrayList<>();
        if ("rox".equals(mode)) {
            result.add(Scene.ROX);
            return result;
        }
        if ("stock".equals(mode)) {
            for (Scene scene : STOCK_SCENES) result.add(scene);
            return result;
        }
        if ("own".equals(mode)) {
            if (photos != null && !photos.isEmpty()) result.addAll(photos);
            else result.add(Scene.ROX);
            return result;
        }
        // Mixed / default / unknown
        if (photos == null || photos.isEmpty()) {
            result.add(Scene.ROX);
        } else {
            for (int i = 0; i < Math.max(photos.size(), STOCK_SCENES.length); i++) {
                result.add(photos.get(i % photos.size()));
                result.add(STOCK_SCENES[i % STOCK_SCENES.length]);
            }
        }
        return result;
    }

    static String nextModeForExplicitShow(String currentMode) {
        return ("stock".equals(currentMode) || "rox".equals(currentMode)) ? "mixed" : currentMode;
    }

    /** Defer consuming explicit wallpaper changes while Home is paused so updated mode applies first. */
    static boolean shouldDeferChange(boolean resumed) {
        return !resumed;
    }

    private WallpaperPlaylist() {}
}
