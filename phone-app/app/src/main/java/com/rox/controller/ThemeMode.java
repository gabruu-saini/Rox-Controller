package com.rox.controller;

import android.content.res.Configuration;

enum ThemeMode {
    SYSTEM("system", "System"), LIGHT("light", "Light"), DARK("dark", "Dark");

    static final String KEY = "theme_mode";
    final String value, label;

    ThemeMode(String value, String label) {
        this.value = value;
        this.label = label;
    }

    static ThemeMode parse(Object value) {
        for (ThemeMode option : values()) if (option.value.equals(value)) return option;
        return SYSTEM;
    }

    boolean isDark(int uiMode) {
        return this == DARK || (this == SYSTEM
                && (uiMode & Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES);
    }
}
