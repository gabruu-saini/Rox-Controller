package com.rox.controller.tv;

import android.view.KeyEvent;
import android.view.View;

import java.util.ArrayList;
import java.util.List;

/**
 * Applies {@link FocusGraph} neighbor links to programmatic Android TV Views so platform focus
 * search and manual key dispatch share a single non-wrapping source of truth.
 */
final class FocusLinks {
    private FocusLinks() {}

    static void bind(List<View[]> rows, int initial, boolean request) {
        List<View> flat = new ArrayList<>();
        int[] widths = new int[rows == null ? 0 : rows.size()];
        if (rows != null) {
            for (int r = 0; r < rows.size(); r++) {
                View[] row = rows.get(r);
                int count = 0;
                if (row != null) {
                    for (View v : row) {
                        if (v != null && v.getVisibility() == View.VISIBLE && v.isEnabled()) {
                            if (v.getId() == View.NO_ID) {
                                v.setId(View.generateViewId());
                            }
                            v.setFocusable(true);
                            flat.add(v);
                            count++;
                        }
                    }
                }
                widths[r] = count;
            }
        }
        int total = flat.size();
        if (total == 0) return;

        for (int i = 0; i < total; i++) {
            View v = flat.get(i);
            View left = flat.get(FocusGraph.neighbor(widths, i, FocusGraph.LEFT));
            View right = flat.get(FocusGraph.neighbor(widths, i, FocusGraph.RIGHT));
            View up = flat.get(FocusGraph.neighbor(widths, i, FocusGraph.UP));
            View down = flat.get(FocusGraph.neighbor(widths, i, FocusGraph.DOWN));
            v.setNextFocusLeftId(left.getId());
            v.setNextFocusRightId(right.getId());
            v.setNextFocusUpId(up.getId());
            v.setNextFocusDownId(down.getId());
        }
        if (request && initial >= 0 && initial < total) {
            focus(flat.get(initial));
        }
    }

    static void focus(View target) {
        if (target == null || target.getVisibility() != View.VISIBLE || !target.isEnabled()) return;
        target.setFocusable(true);
        target.requestFocus();
    }

    static boolean isConfirmKey(int keyCode) {
        return keyCode == KeyEvent.KEYCODE_DPAD_CENTER
                || keyCode == KeyEvent.KEYCODE_ENTER
                || keyCode == KeyEvent.KEYCODE_NUMPAD_ENTER;
    }

    static boolean isBackKey(int keyCode) {
        return keyCode == KeyEvent.KEYCODE_BACK || keyCode == KeyEvent.KEYCODE_ESCAPE;
    }
}
