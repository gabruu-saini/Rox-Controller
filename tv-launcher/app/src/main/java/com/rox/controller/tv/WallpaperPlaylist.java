package com.rox.controller.tv;

import java.io.File;
import java.util.ArrayList;
import java.util.List;

/** Stock entries are procedural scenes, never files in the user's editable album. */
final class WallpaperPlaylist {
    enum Scene { ALPINE, DUNES, COAST }

    static List<Object> build(String mode, List<File> photos) {
        List<Object> result = new ArrayList<>();
        Scene[] scenes = Scene.values();
        if ("own".equals(mode)) {
            result.addAll(photos);
            if (result.isEmpty()) result.add(Scene.ALPINE);
        } else if ("stock".equals(mode) || photos.isEmpty()) {
            for (Scene scene : scenes) result.add(scene);
        } else {
            for (int i = 0; i < Math.max(photos.size(), scenes.length); i++) {
                result.add(photos.get(i % photos.size()));
                result.add(scenes[i % scenes.length]);
            }
        }
        return result;
    }

    private WallpaperPlaylist() {}
}
