package com.rox.controller;

enum GlassFinish {
    FROSTED("frosted", "Frosted"), LIQUID("liquid", "Liquid");

    static final String KEY = "glass_finish";
    final String value, label;

    GlassFinish(String value, String label) {
        this.value = value;
        this.label = label;
    }

    static GlassFinish parse(Object value) {
        for (GlassFinish finish : values()) if (finish.value.equals(value)) return finish;
        return LIQUID;
    }
}
