package com.rox.controller.tv;

import org.junit.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.List;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.junit.Assert.*;

/** Ensures zero TV source, manifest, or resource XML requests display refresh-rate or color-mode switches. */
public class HdmiModeGuardTest {
    private static final String[] FORBIDDEN = {
            "setFrameRate",
            "clearFrameRate",
            "setFrameRateWithChangeStrategy",
            "setRequestedFrameRate",
            "preferredDisplayModeId",
            "setPreferredDisplayModeId",
            "preferredRefreshRate",
            "setPreferredRefreshRate",
            "preferredMinDisplayRefreshRate",
            "preferredMaxDisplayRefreshRate",
            "setDesiredDisplayModeSpecs",
            "setColorMode",
            "colorMode",
            "COLOR_MODE_HDR",
            "COLOR_MODE_WIDE_COLOR_GAMUT",
            "peak_refresh_rate",
            "min_refresh_rate",
            "FLAG_KEEP_DISPLAY_MODE"
    };

    private static final Pattern FORBIDDEN_PATTERN;
    static {
        StringBuilder sb = new StringBuilder("\\b(");
        for (int i = 0; i < FORBIDDEN.length; i++) {
            if (i > 0) sb.append('|');
            sb.append(Pattern.quote(FORBIDDEN[i]));
        }
        sb.append(")\\b");
        FORBIDDEN_PATTERN = Pattern.compile(sb.toString());
    }

    static String stripComments(String src) {
        // Strip //, /* */, and <!-- --> while preserving string literals.
        StringBuilder out = new StringBuilder(src.length());
        int n = src.length();
        boolean inStr = false;
        boolean inChar = false;
        for (int i = 0; i < n; ) {
            char c = src.charAt(i);
            if (inStr) {
                out.append(c);
                if (c == '\\' && i + 1 < n) { out.append(src.charAt(i + 1)); i += 2; continue; }
                if (c == '"') inStr = false;
                i++;
                continue;
            }
            if (inChar) {
                out.append(c);
                if (c == '\\' && i + 1 < n) { out.append(src.charAt(i + 1)); i += 2; continue; }
                if (c == '\'') inChar = false;
                i++;
                continue;
            }
            if (c == '/' && i + 1 < n && src.charAt(i + 1) == '/') {
                while (i < n && src.charAt(i) != '\n') i++;
                continue;
            }
            if (c == '/' && i + 1 < n && src.charAt(i + 1) == '*') {
                i += 2;
                while (i + 1 < n && !(src.charAt(i) == '*' && src.charAt(i + 1) == '/')) {
                    if (src.charAt(i) == '\n') out.append('\n');
                    i++;
                }
                i = Math.min(n, i + 2);
                continue;
            }
            if (c == '<' && src.startsWith("<!--", i)) {
                int end = src.indexOf("-->", i + 4);
                if (end < 0) break;
                for (int j = i; j < end + 3; j++) if (src.charAt(j) == '\n') out.append('\n');
                i = end + 3;
                continue;
            }
            if (c == '"') inStr = true;
            else if (c == '\'') inChar = true;
            out.append(c);
            i++;
        }
        return out.toString();
    }

    @Test public void guardPatternPositiveAndNegativeFixtures() {
        assertTrue(FORBIDDEN_PATTERN.matcher(stripComments("w.preferredDisplayModeId = 2;")).find());
        assertTrue(FORBIDDEN_PATTERN.matcher(stripComments("surface.setFrameRate(24f, 0);")).find());
        assertTrue(FORBIDDEN_PATTERN.matcher(stripComments("android:colorMode=\"hdr\"")).find());
        assertTrue(FORBIDDEN_PATTERN.matcher(stripComments("String k = \"peak_refresh_rate\";")).find());
        // Comments stripped cleanly; allowed immersive/metrics calls pass.
        assertFalse(FORBIDDEN_PATTERN.matcher(stripComments("// setFrameRate ignored in comment\ngetRealMetrics(dm);")).find());
        assertFalse(FORBIDDEN_PATTERN.matcher(stripComments("SYSTEM_UI_FLAG_IMMERSIVE_STICKY")).find());
    }

    @Test public void productionSourcesManifestAndResourcesRequestNoModeSwitches() throws IOException {
        Path mainRoot = Paths.get("src/main");
        assertTrue(Files.isDirectory(mainRoot));
        List<Path> files;
        try (Stream<Path> s = Files.walk(mainRoot)) {
            files = s.filter(Files::isRegularFile)
                    .filter(p -> {
                        String n = p.getFileName().toString();
                        return n.endsWith(".java") || n.endsWith(".xml");
                    })
                    .collect(Collectors.toList());
        }
        assertFalse("Expected nonempty src/main files", files.isEmpty());
        for (Path p : files) {
            String stripped = stripComments(new String(Files.readAllBytes(p), StandardCharsets.UTF_8));
            assertFalse("Forbidden display mode API in " + mainRoot.relativize(p),
                    FORBIDDEN_PATTERN.matcher(stripped).find());
        }
    }
}
