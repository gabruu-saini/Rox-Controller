package com.rox.controller;

import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.RadioButton;
import android.widget.RadioGroup;
import android.widget.TextView;

import java.util.function.Consumer;
import java.util.function.Function;

/** Both hosts redraw their own content without dismissing the window or restarting setup. */
final class AppearanceControls {
    private AppearanceControls() {}

    static LinearLayout create(MainActivity activity, Runnable onChanged) {
        Appearance current = Appearance.load(activity);
        LinearLayout box = new LinearLayout(activity);
        box.setOrientation(LinearLayout.VERTICAL);
        addSelector(activity, box, "UI Style", UiStyle.values(), current.style, s -> s.label,
                style -> change(activity, new Appearance(style, current.mode, current.finish), onChanged));
        addSelector(activity, box, "Theme Mode", ThemeMode.values(), current.mode, m -> m.label,
                mode -> change(activity, new Appearance(current.style, mode, current.finish), onChanged));
        if (current.style == UiStyle.IOS_GLASS) {
            addSelector(activity, box, "Glass Finish", GlassFinish.values(), current.finish, f -> f.label,
                    finish -> change(activity, new Appearance(current.style, current.mode, finish), onChanged));
        }
        return box;
    }

    private static void change(MainActivity activity, Appearance choice, Runnable onChanged) {
        choice.save(activity);
        activity.syncTvAppearance(choice);
        activity.applyAppearance();
        onChanged.run();
    }

    static <T> void addSelector(MainActivity activity, LinearLayout box, String title,
                                T[] options, T selected, Function<T, String> label,
                                Consumer<T> select) {
        UiKit.Colors c = activity.palette();
        TextView heading = new TextView(activity);
        heading.setText(title);
        heading.setTypeface(UiKit.sansMedium());
        heading.setTextSize(14);
        heading.setTextColor(c.onSurface);
        heading.setPadding(0, UiKit.dp(activity, 12), 0, UiKit.dp(activity, 6));
        box.addView(heading);

        RadioGroup row = new RadioGroup(activity);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setBackground(UiKit.shape(activity, c.surfaceHigh, 99));
        int pad = UiKit.dp(activity, 4);
        row.setPadding(pad, pad, pad, pad);
        for (T option : options) {
            boolean active = option == selected;
            RadioButton button = new RadioButton(activity);
            button.setId(View.generateViewId());
            button.setButtonDrawable(null);
            button.setGravity(Gravity.CENTER);
            button.setText(label.apply(option));
            button.setTextSize(14);
            button.setTypeface(active ? UiKit.sansBold() : UiKit.sansMedium());
            button.setTextColor(active ? c.onPrimary : c.onSurfaceVariant);
            button.setBackground(UiKit.ripple(activity, active ? c.primary : 0, 99, c.ripple));
            button.setPadding(0, 0, 0, 0);
            button.setMinHeight(UiKit.dp(activity, 48));
            row.addView(button, new RadioGroup.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
            button.setChecked(active);
            button.setOnClickListener(v -> {
                if (!active) select.accept(option);
            });
        }
        box.addView(row);
    }
}
