package com.rox.controller;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

public class TvSettingsClientTest {

    @Test
    public void handles404FallbackWithExactUpdateMessage() {
        TvSettingsClient.SettingsSnapshot snap = TvSettingsClient.fromResponses(
                404, null, "Not Found",
                404, null, "Not Found");
        assertTrue(snap.needsTvUpdate);
        assertFalse(snap.isReady());
        assertEquals(
                "Update Rox Controller on your TV to v0.12.0+ to use remote TV Settings",
                snap.error);
    }

    @Test
    public void handles401AndTransportErrors() throws Exception {
        TvSettingsClient.SettingsSnapshot unauth = TvSettingsClient.fromResponses(
                401, new JSONObject().put("error", "not paired"), "not paired",
                401, null, "");
        assertFalse(unauth.needsTvUpdate);
        assertFalse(unauth.isReady());
        assertTrue(unauth.error.contains("not paired"));

        TvSettingsClient.SettingsSnapshot err = TvSettingsClient.fromResponses(
                0, null, "timeout",
                0, null, "timeout");
        assertFalse(err.needsTvUpdate);
        assertFalse(err.isReady());
        assertEquals("timeout", err.error);
    }

    @Test
    public void capabilityFlagsDriveSectionVisibility() throws Exception {
        JSONObject caps = new JSONObject()
                .put("ok", true)
                .put("hasAudio", true)
                .put("hasUiSounds", false)
                .put("hasBrightness", false)
                .put("hasScreenTimeout", false)
                .put("hasStayAwake", false)
                .put("hasFontScale", false)
                .put("hasCaptions", false)
                .put("hasScreensaver", false)
                .put("hasAnimScales", true)
                .put("hasHdmiInputs", true)
                .put("hasHdmiCec", false)
                .put("hasPrivateDns", true)
                .put("hasAutoTime", false)
                .put("hasClock24h", false)
                .put("hasDeviceName", false)
                .put("hasSystemPower", false)
                .put("hasApps", true)
                .put("hasAppManagement", false);

        JSONObject stateNoInputs = new JSONObject()
                .put("ok", true)
                .put("hdmi", new JSONObject().put("inputs", new JSONArray()));

        TvSettingsClient.SettingsSnapshot snap = TvSettingsClient.fromResponses(
                200, caps, "", 200, stateNoInputs, "");
        assertTrue(snap.isReady());
        assertTrue(snap.showAudio());
        assertFalse(snap.showUiSounds());
        assertFalse(snap.showBrightness());
        assertTrue(snap.showDisplay()); // because animScales is true
        assertFalse(snap.showHdmiInputs()); // hidden when empty list
        assertFalse(snap.showHdmiCec());
        assertTrue(snap.showPrivateDns());
        assertTrue(snap.showNetworkTime());
        assertFalse(snap.showSystemPower());
        assertTrue(snap.showApps());
        assertFalse(snap.showAppManagement());
        assertFalse(snap.hasBrightnessApiV1());

        JSONObject v1Caps = new JSONObject(caps.toString())
                .put("hasBrightness", true)
                .put("brightnessApi", 1);
        JSONObject v1State = new JSONObject(stateNoInputs.toString())
                .put("display", new JSONObject()
                        .put("brightness", 153)
                        .put("brightnessState", new JSONObject()
                                .put("ok", true)
                                .put("percent", 60)
                                .put("value", 153)
                                .put("dimAlpha", 76)
                                .put("scope", "launcher")
                                .put("hardware", "unavailable")
                                .put("systemValue", JSONObject.NULL)
                                .put("revision", 5)));
        TvSettingsClient.SettingsSnapshot v1Snap = TvSettingsClient.fromResponses(
                200, v1Caps, "", 200, v1State, "");
        assertTrue(v1Snap.showBrightness());
        assertTrue(v1Snap.hasBrightnessApiV1());
        assertNotNull(v1Snap.brightnessState());
        assertEquals(60, v1Snap.brightnessState().percent);
    }

    @Test
    public void validatesDnsHostnamesAndDeviceNames() {
        assertTrue(TvSettingsClient.isValidDnsHostname("dns.adguard-dns.com"));
        assertTrue(TvSettingsClient.isValidDnsHostname("one.one.one.one"));
        assertFalse(TvSettingsClient.isValidDnsHostname(""));
        assertFalse(TvSettingsClient.isValidDnsHostname("1.1.1.1"));
        assertFalse(TvSettingsClient.isValidDnsHostname("dns.google."));
        assertFalse(TvSettingsClient.isValidDnsHostname("localhost"));
        assertFalse(TvSettingsClient.isValidDnsHostname("bad host.com"));
        assertFalse(TvSettingsClient.isValidDnsHostname("dns.example.com;id"));
        assertFalse(TvSettingsClient.isValidDnsHostname("dns.example.com:853"));
        assertFalse(TvSettingsClient.isValidDnsHostname("123.456.789.012"));

        assertTrue(TvSettingsClient.isValidDeviceName("Living Room TV"));
        assertTrue(TvSettingsClient.isValidDeviceName("Dad's TV_2.0-HD"));
        assertFalse(TvSettingsClient.isValidDeviceName(""));
        assertFalse(TvSettingsClient.isValidDeviceName("   "));
        assertFalse(TvSettingsClient.isValidDeviceName("TV;reboot"));
        assertFalse(TvSettingsClient.isValidDeviceName("A".repeat(49)));
    }
}
