package com.rox.controller;

import org.junit.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;

import static org.junit.Assert.*;

public class RemotePillSourceTest {
    private static String read(String name) throws IOException {
        return new String(Files.readAllBytes(Paths.get("src/main/java/com/rox/controller").resolve(name)),
                StandardCharsets.UTF_8);
    }

    @Test public void splitPillWiringSafetyAndSemantics() throws Exception {
        String pill = read("SplitPillRow.java");
        assertTrue(pill.contains("LAYOUT_DIRECTION_LTR"));
        assertTrue(pill.contains("areAnimatorsEnabled"));
        assertTrue(pill.contains("motionReduced"));
        assertTrue(pill.contains("setResizing"));
        assertTrue(pill.contains("Mute TV"));
        assertTrue(pill.contains("Unmute TV"));
        assertTrue(pill.contains("Show TV brightness"));
        assertTrue(pill.contains("Reset TV brightness to clear"));
        assertTrue(pill.contains("setStateDescription"));

        String main = read("MainActivity.java");
        assertTrue(main.contains("SplitPillRow"));
        assertTrue(main.contains("brightnessControl"));
        assertTrue(main.contains("SplitPillState.HEIGHT_DP"));
        assertFalse("Phone must never call internal tvd routes", main.contains("/internal/"));
        assertFalse("Saved state must never store split_pill_peer host/token",
                main.contains("\"split_pill_peer\""));
        assertTrue(main.contains("\"split_pill_peer_id\""));
        assertFalse("Split pill display icon must use plain SPEAKER",
                main.contains("muted ? UiKit.IconView.MUTE : UiKit.IconView.VOLUP"));
        assertTrue(pill.contains("UiKit.IconView.SPEAKER"));
        assertTrue(pill.contains("widthScratch"));

        String api = read("TvApi.java");
        assertTrue(api.contains("/api/brightness"));
        assertFalse(api.contains("/internal/"));

        String dlg = read("TvSettingsDialog.java");
        assertTrue(dlg.contains("hasBrightnessApiV1"));
        assertTrue(dlg.contains("Reset brightness"));
        assertTrue(dlg.contains("System brightness · device dependent"));

        String glass = read("GlassSurface.java");
        assertTrue(glass.contains("setResizing"));
        assertTrue(glass.contains("!resizing"));

        String uikit = read("UiKit.java");
        assertTrue(uikit.contains("static final String SUN = \"sun\";"));
        assertTrue(uikit.contains("static final String SPEAKER = \"speaker\";"));
    }
}
