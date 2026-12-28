package com.rox.controller;

import org.json.JSONException;
import org.json.JSONObject;

/** The launcher owns these options. Keep them separate from local phone appearance preferences. */
final class TvDisplayConfig {
    static final String MODE = "wallpaper_mode";
    static final String TIMEOUT = "screensaver_timeout_sec";

    enum Mode {
        OWN("own", "Own"), MIXED("mixed", "Mixed"), STOCK("stock", "Stock"), ROX("rox", "Rox");

        final String value, label;
        Mode(String value, String label) {
            this.value = value;
            this.label = label;
        }

        static Mode parse(Object raw) {
            for (Mode mode : values()) if (mode.value.equals(raw)) return mode;
            return MIXED;
        }
    }

    enum Timeout {
        OFF(0), TWO(120), FIVE(300), TEN(600), FIFTEEN(900);

        final int seconds;
        Timeout(int seconds) { this.seconds = seconds; }
        String label() { return seconds == 0 ? "Off" : seconds / 60 + "m"; }

        static Timeout parse(Object raw) {
            if (raw instanceof Integer || raw instanceof Long) {
                for (Timeout t : values()) if (t.seconds == ((Number) raw).longValue()) return t;
            }
            return OFF;
        }
    }

    interface Edit {
        void apply(JSONObject config) throws JSONException;
    }

    static Edit appearance(Appearance choice) {
        return config -> config.put(UiStyle.KEY, choice.style.value)
                .put(ThemeMode.KEY, choice.mode.value)
                .put(GlassFinish.KEY, choice.finish.value);
    }

    static Edit wallpaper(Mode choice) {
        return config -> config.put(MODE, choice.value).put("use_wallpaper", true);
    }

    static Edit timeout(Timeout choice) {
        return config -> config.put(TIMEOUT, choice.seconds);
    }

    // Older launchers ignore unknown keys, but a POST would still replace their whole layout.
    static boolean supported(JSONObject config) {
        return config != null && config.has(UiStyle.KEY) && config.has(ThemeMode.KEY)
                && config.has(GlassFinish.KEY) && config.has(MODE) && config.has(TIMEOUT);
    }

    static boolean roxSupported(JSONObject configResponse) {
        return configResponse != null && Boolean.TRUE.equals(configResponse.opt("roxStudio"));
    }

    static Mode[] supportedModes(boolean roxStudio) {
        return roxStudio
                ? Mode.values()
                : new Mode[]{Mode.OWN, Mode.MIXED, Mode.STOCK};
    }

    static JSONObject merge(JSONObject current, Edit edit) throws JSONException {
        return merge(current, edit, true);
    }

    static JSONObject merge(JSONObject current, Edit edit, boolean roxStudio) throws JSONException {
        if (!supported(current)) return null;
        JSONObject copy = new JSONObject(current.toString());
        edit.apply(copy);
        if (!roxStudio && Mode.ROX.value.equals(copy.opt(MODE))) {
            return null;
        }
        return copy;
    }

    /** Setup deliberately replaces the layout, but not the TV's slideshow mode or inactivity timer. */
    static void addToPlan(JSONObject plan, JSONObject previous, Appearance choice) throws JSONException {
        appearance(choice).apply(plan);
        plan.put(MODE, Mode.parse(previous == null ? null : previous.opt(MODE)).value);
        plan.put(TIMEOUT, Timeout.parse(previous == null ? null : previous.opt(TIMEOUT)).seconds);
    }

    private TvDisplayConfig() {}
}
