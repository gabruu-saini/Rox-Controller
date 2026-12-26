package com.rox.controller;

import android.content.Context;
import android.content.SharedPreferences;

import java.util.function.BiConsumer;
import java.util.function.Function;

/** Access only appearance keys, not a copy of all app preferences. */
final class Appearance {
    final UiStyle style;
    final ThemeMode mode;
    final GlassFinish finish;

    Appearance(UiStyle style, ThemeMode mode) {
        this(style, mode, GlassFinish.LIQUID);
    }

    Appearance(UiStyle style, ThemeMode mode, GlassFinish finish) {
        this.style = style;
        this.mode = mode;
        this.finish = finish;
    }

    static Appearance read(Function<String, ?> get) {
        return new Appearance(UiStyle.parse(safeGet(get, UiStyle.KEY)),
                ThemeMode.parse(safeGet(get, ThemeMode.KEY)),
                GlassFinish.parse(safeGet(get, GlassFinish.KEY)));
    }

    private static Object safeGet(Function<String, ?> get, String key) {
        try {
            return get.apply(key);
        } catch (ClassCastException wrongPreferenceType) {
            return null;
        }
    }

    void write(BiConsumer<String, String> put) {
        put.accept(UiStyle.KEY, style.value);
        put.accept(ThemeMode.KEY, mode.value);
        put.accept(GlassFinish.KEY, finish.value);
    }

    static Appearance load(Context c) {
        SharedPreferences prefs = c.getSharedPreferences("tvremote", Context.MODE_PRIVATE);
        return read(key -> prefs.getString(key, null));
    }

    void save(Context c) {
        SharedPreferences.Editor editor = c.getSharedPreferences("tvremote", Context.MODE_PRIVATE).edit();
        write(editor::putString);
        editor.apply();
    }
}
