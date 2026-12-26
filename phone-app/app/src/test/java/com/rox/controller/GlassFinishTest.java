package com.rox.controller;

import org.junit.Test;

import java.util.HashMap;
import java.util.Map;

import static org.junit.Assert.assertEquals;

public class GlassFinishTest {
    @Test public void newAndUpgradedInstallsDefaultToLiquid() {
        assertEquals(GlassFinish.LIQUID, Appearance.read(key -> null).finish);
        Map<String, String> old = Map.of("ui_style", "ios_glass", "theme_mode", "dark");
        Appearance upgraded = Appearance.read(old::get);
        assertEquals(UiStyle.IOS_GLASS, upgraded.style);
        assertEquals(ThemeMode.DARK, upgraded.mode);
        assertEquals(GlassFinish.LIQUID, upgraded.finish);
    }

    @Test public void invalidFinishDoesNotResetOtherPreferences() {
        for (Object bad : new Object[]{null, "", " ", "unknown", "FROSTED", "frosted ", 1, true}) {
            assertEquals(GlassFinish.LIQUID, GlassFinish.parse(bad));
        }
        Appearance loaded = Appearance.read(key -> {
            if ("glass_finish".equals(key)) throw new ClassCastException();
            return "ui_style".equals(key) ? "ios_glass" : "light";
        });
        assertEquals(GlassFinish.LIQUID, loaded.finish);
        assertEquals(UiStyle.IOS_GLASS, loaded.style);
        assertEquals(ThemeMode.LIGHT, loaded.mode);
    }

    @Test public void bothFinishesPersistEvenWhenGlassIsHidden() {
        Map<String, String> store = new HashMap<>();
        for (GlassFinish finish : GlassFinish.values()) {
            for (UiStyle style : UiStyle.values()) {
                for (ThemeMode mode : ThemeMode.values()) {
                    new Appearance(style, mode, finish).write(store::put);
                    assertEquals(finish == GlassFinish.LIQUID ? "liquid" : "frosted", store.get("glass_finish"));
                    Appearance loaded = Appearance.read(store::get);
                    assertEquals(style, loaded.style);
                    assertEquals(mode, loaded.mode);
                    assertEquals(finish, loaded.finish);
                }
            }
        }
    }

    @Test public void preAndroid12AlwaysUsesLayeredFallback() {
        for (GlassFinish finish : GlassFinish.values()) {
            for (int api : new int[]{26, 30}) {
                assertEquals(GlassRenderTier.LAYERED_FALLBACK, GlassRenderTier.resolve(api, finish));
            }
        }
    }

    @Test public void android12UsesBlurForBothFinishes() {
        for (GlassFinish finish : GlassFinish.values()) {
            for (int api : new int[]{31, 32}) {
                assertEquals(GlassRenderTier.BLUR_FROSTED, GlassRenderTier.resolve(api, finish));
            }
        }
    }

    @Test public void android13AndLaterReserveAgslForLiquid() {
        for (int api : new int[]{33, 34, 35, 36}) {
            assertEquals(GlassRenderTier.AGSL_LIQUID, GlassRenderTier.resolve(api, GlassFinish.LIQUID));
            assertEquals(GlassRenderTier.BLUR_FROSTED, GlassRenderTier.resolve(api, GlassFinish.FROSTED));
        }
    }
}
