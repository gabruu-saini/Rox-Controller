package com.rox.controller.tv;

import org.junit.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.junit.Assert.*;

/** Static guard verifying every interactive TV surface wires FocusLinks, Back routes, and passive overlays. */
public class TvNavigationSourceTest {
    private static Path srcDir() {
        return Paths.get("src/main/java/com/rox/controller/tv");
    }

    private static String read(String file) throws IOException {
        return new String(Files.readAllBytes(srcDir().resolve(file)), StandardCharsets.UTF_8);
    }

    @Test public void directionalSettersLiveOnlyInFocusLinks() throws IOException {
        try (Stream<Path> s = Files.list(srcDir())) {
            List<Path> files = s.filter(p -> p.toString().endsWith(".java")).collect(Collectors.toList());
            assertTrue(files.size() >= 30);
            for (Path p : files) {
                String name = p.getFileName().toString();
                String text = new String(Files.readAllBytes(p), StandardCharsets.UTF_8);
                if ("FocusLinks.java".equals(name)) {
                    assertTrue(text.contains("setNextFocusLeftId"));
                    assertTrue(text.contains("setNextFocusRightId"));
                    assertTrue(text.contains("setNextFocusUpId"));
                    assertTrue(text.contains("setNextFocusDownId"));
                } else {
                    assertFalse(name + " must route directional wiring through FocusLinks",
                            text.contains("setNextFocusLeftId") || text.contains("setNextFocusRightId")
                                    || text.contains("setNextFocusUpId") || text.contains("setNextFocusDownId"));
                }
            }
        }
    }

    @Test public void interactiveModalsUseFocusLinksAndBackRouting() throws IOException {
        for (String modal : new String[]{
                "SettingsTray.java", "InputsMenu.java", "PairingPrompt.java",
                "QrPairDialog.java", "LocalSendActivity.java"}) {
            String src = read(modal);
            assertTrue(modal + " must call FocusLinks.bind", src.contains("FocusLinks.bind("));
            assertTrue(modal + " must use FocusGraph", src.contains("FocusGraph."));
        }
        assertTrue(read("QrPairDialog.java").contains("setOnKeyListener"));
        assertTrue(read("QrPairDialog.java").contains("Close"));
        assertTrue(read("PairingPrompt.java").contains("FocusLinks.focus(buttons[0])"));
        assertTrue(read("PairingPrompt.java").contains("Don't allow"));
        assertTrue(read("LocalSendActivity.java").contains("onBackPressed"));
        assertTrue(read("HomeActivity.java").contains("FocusLinks.isBackKey"));
        assertTrue(read("StatusOverlay.java").contains("FLAG_NOT_FOCUSABLE"));
        assertTrue(read("StatusOverlay.java").contains("FLAG_NOT_TOUCHABLE"));
        String dimmer = read("BrightnessDimmer.java");
        assertTrue(dimmer.contains("FLAG_NOT_FOCUSABLE"));
        assertTrue(dimmer.contains("FLAG_NOT_TOUCHABLE"));
        assertTrue(dimmer.contains("FLAG_LAYOUT_IN_SCREEN"));
        assertFalse("BrightnessDimmer must never request focus", dimmer.contains("requestFocus"));
        assertTrue(read("SettingsTray.java").contains("new String[]{\"brightness\"}"));
        assertTrue(read("SettingsTray.java").contains("makeBar(R.drawable.ic_brightness)"));
    }

    @Test public void noUnclassifiedDialogOrOverlayWindowTypes() throws IOException {
        Set<String> allowedDialogs = new HashSet<>(Collections.singletonList("QrPairDialog.java"));
        Set<String> allowedOverlays = new HashSet<>(Arrays.asList("PairingPrompt.java", "StatusOverlay.java", "BrightnessDimmer.java"));
        try (Stream<Path> s = Files.list(srcDir())) {
            for (Path p : s.filter(f -> f.toString().endsWith(".java")).collect(Collectors.toList())) {
                String name = p.getFileName().toString();
                String src = new String(Files.readAllBytes(p), StandardCharsets.UTF_8);
                if (src.contains("new Dialog(")) {
                    assertTrue("Unclassified Dialog in " + name, allowedDialogs.contains(name));
                }
                if (src.contains("TYPE_APPLICATION_OVERLAY")) {
                    assertTrue("Unclassified overlay in " + name, allowedOverlays.contains(name));
                }
            }
        }
    }
}
