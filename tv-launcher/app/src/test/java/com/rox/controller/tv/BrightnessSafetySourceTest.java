package com.rox.controller.tv;

import org.junit.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

import static org.junit.Assert.*;

/** Guards new TV brightness and Rox Studio files against shell/package-disable/dim-behind regressions. */
public class BrightnessSafetySourceTest {
    private static String read(String name) throws IOException {
        Path p = Paths.get("src/main/java/com/rox/controller/tv").resolve(name);
        return new String(Files.readAllBytes(p), StandardCharsets.UTF_8);
    }

    @Test public void brightnessAndStudioSourcesAreSafe() throws IOException {
        String[] files = {
                "BrightnessPolicy.java", "BrightnessEngine.java", "BrightnessDimmer.java",
                "RoxStudioLayout.java", "RoxStudio.java", "WallpaperSlot.java",
                "PhoneServer.java", "AndroidTvSettingsStore.java", "TvSettingsController.java"
        };
        for (String f : files) {
            String raw = read(f);
            String stripped = HdmiModeGuardTest.stripComments(raw);
            assertFalse(f + " must not disable packages", stripped.contains("pm disable"));
            assertFalse(f + " must not hide packages", stripped.contains("pm hide"));
            assertFalse(f + " must not use FLAG_DIM_BEHIND", stripped.contains("FLAG_DIM_BEHIND"));
            assertFalse(f + " must not call raw shell brightness",
                    stripped.contains("settings put system screen_brightness"));
        }
        String dimmer = read("BrightnessDimmer.java");
        assertTrue(dimmer.contains("MAX_DIM_ALPHA"));
        assertTrue(dimmer.contains("HYBRID_MAX_DIM_ALPHA") || dimmer.contains("capForObscuringOpacity"));
        assertTrue(read("RoxStudio.java").contains("Bitmap.Config.RGB_565"));
        assertFalse(read("RoxStudio.java").contains("FileOutputStream"));
        assertFalse(read("AndroidTvSettingsStore.java").contains("public boolean hasBrightness()"));
    }
}
