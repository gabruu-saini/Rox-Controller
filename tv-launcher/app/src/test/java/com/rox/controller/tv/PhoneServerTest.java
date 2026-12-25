package com.rox.controller.tv;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;

public class PhoneServerTest {

    @Test
    public void parseFocusedPkgHandlesCurrentFocusAndFocusedAppFallback() {
        String winFocus = "  mCurrentFocus=Window{1f1a590 u0 com.rox.controller.tv/com.rox.controller.tv.HomeActivity}\n";
        assertEquals("com.rox.controller.tv", PhoneServer.parseFocusedPkg(winFocus));

        String winFallback = "  mCurrentFocus=null\n"
                + "  mFocusedApp=ActivityRecord{141826687 u0 com.plexapp.android/.MainActivityDefault t8}\n";
        assertEquals("com.plexapp.android", PhoneServer.parseFocusedPkg(winFallback));

        assertEquals("", PhoneServer.parseFocusedPkg("  mCurrentFocus=null\n"));
        assertEquals("", PhoneServer.parseFocusedPkg(""));
    }

    @Test
    public void shortResourceIdFiltersObfuscatedAndTruncates() {
        assertEquals("", PhoneServer.shortResourceId("com.android.vending:id/0_resource_name_obfuscated"));
        assertEquals("", PhoneServer.shortResourceId("0_resource_name_obfuscated"));
        assertEquals("", PhoneServer.shortResourceId("  "));
        assertEquals("homeUrlInput", PhoneServer.shortResourceId("net.mrowser:id/homeUrlInput"));
        assertEquals("very_long_resource_identifier_na",
                PhoneServer.shortResourceId("com.example:id/very_long_resource_identifier_name_over_32"));
    }

    @Test
    public void parseOverlaySpecValidatesModeBoundsAndSanitizesText() {
        assertNull(PhoneServer.parseOverlaySpec("bogus", "t", "d", "50", "x"));
        assertNull(PhoneServer.parseOverlaySpec("", "t", "d", "50", "x"));

        StatusOverlay.Spec setup = PhoneServer.parseOverlaySpec(
                " SETUP ",
                "Rox\n\tSetup  " + "A".repeat(80),
                "Configuring\r\n" + "B".repeat(120),
                "145",
                "ignored");
        assertNotNull(setup);
        assertEquals("setup", setup.mode);
        assertEquals(48, setup.title.length());
        assertEquals(96, setup.detail.length());
        assertEquals(100, setup.pct);

        StatusOverlay.Spec setupLow = PhoneServer.parseOverlaySpec("setup", "Title", "Detail", "-12", "");
        assertNotNull(setupLow);
        assertEquals(0, setupLow.pct);

        StatusOverlay.Spec setupBadPct = PhoneServer.parseOverlaySpec("setup", "Title", "Detail", "abc", "");
        assertNotNull(setupBadPct);
        assertEquals(-1, setupBadPct.pct);

        StatusOverlay.Spec ai = PhoneServer.parseOverlaySpec("ai", "", "", "", "  Thinking\n\u0007 " + "X".repeat(100));
        assertNotNull(ai);
        assertEquals("ai", ai.mode);
        assertEquals(64, ai.text.length());
        assertEquals("Thinking X", ai.text.substring(0, 10));

        StatusOverlay.Spec clr = PhoneServer.parseOverlaySpec("clear", "", "", "", "");
        assertNotNull(clr);
        assertEquals("clear", clr.mode);
    }
}
