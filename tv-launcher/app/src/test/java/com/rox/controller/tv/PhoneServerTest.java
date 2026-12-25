package com.rox.controller.tv;

import org.junit.Test;

import static org.junit.Assert.assertEquals;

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
}
