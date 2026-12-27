package com.rox.controller;

import org.junit.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.Assert.*;

/** Ensures top-level More tab remains strictly six compact rows and watchdog lives inside Advanced only. */
public class MoreNavigationTest {
    @Test public void moreTabHasExactlySixRowsAndNoWatchdogRow() throws IOException {
        String main = new String(Files.readAllBytes(Paths.get("src/main/java/com/rox/controller/MainActivity.java")),
                StandardCharsets.UTF_8);
        int start = main.indexOf("private ScrollView buildMoreTab()");
        assertTrue(start > 0);
        int end = main.indexOf("private void refreshUndoCardVisibility()", start);
        if (end < 0) end = main.indexOf("    private ", start + 40);
        assertTrue(end > start);
        String body = main.substring(start, end);

        Pattern rowPattern = Pattern.compile("buildCompactMoreRow\\s*\\([^,]+,\\s*[^,]+,\\s*\"([^\"]+)\"");
        Matcher m = rowPattern.matcher(body);
        List<String> titles = new ArrayList<>();
        while (m.find()) titles.add(m.group(1));
        assertEquals(6, titles.size());
        assertEquals("TV Settings", titles.get(0));
        assertEquals("AI Voice Assistant", titles.get(1));
        assertEquals("Wallpaper / Photos", titles.get(2));
        assertEquals("Setup & Pairing", titles.get(3));
        assertEquals("Check for Updates", titles.get(4));
        assertEquals("Advanced ▸", titles.get(5));
        assertFalse(body.contains("Keep Rox as Home"));
        assertTrue(body.contains("api.samePairing(peer)"));
        assertTrue(body.contains("api.pairedSnapshot()"));

        String sheet = new String(Files.readAllBytes(Paths.get("src/main/java/com/rox/controller/MoreAdvancedSheet.java")),
                StandardCharsets.UTF_8);
        assertTrue(sheet.contains("bindWatchdogRow("));
        assertTrue(sheet.contains("Keep Rox as Home"));
        int receiveIdx = sheet.indexOf("\"Receive Files on TV\"");
        int wdIdx = sheet.indexOf("bindWatchdogRow(activity, colors, list, cb, d);");
        assertTrue(receiveIdx > 0 && wdIdx > receiveIdx);
    }
}
