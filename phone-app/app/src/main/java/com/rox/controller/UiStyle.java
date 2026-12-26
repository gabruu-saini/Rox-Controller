package com.rox.controller;

enum UiStyle {
    MATERIAL3("material3", "Material 3"), IOS_GLASS("ios_glass", "iOS Glass");

    static final String KEY = "ui_style";
    final String value, label;

    UiStyle(String value, String label) {
        this.value = value;
        this.label = label;
    }

    static UiStyle parse(Object value) {
        for (UiStyle option : values()) if (option.value.equals(value)) return option;
        return MATERIAL3;
    }
}
