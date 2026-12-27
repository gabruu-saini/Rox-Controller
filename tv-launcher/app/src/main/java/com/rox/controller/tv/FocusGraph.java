package com.rox.controller.tv;

/**
 * Pure Java single source of truth for ragged-row D-pad neighbor resolution, key-based focus
 * restoration, press-repeat gating, and modal Back routing. Zero Android dependencies.
 */
final class FocusGraph {
    static final int LEFT = 0;
    static final int RIGHT = 1;
    static final int UP = 2;
    static final int DOWN = 3;

    enum Surface {
        HOME_TOP,
        HOME_RECENTS,
        HOME_DOCK,
        HOME_GRID,
        TRAY_QUICK,
        TRAY_APPEARANCE,
        INPUTS_MENU,
        PAIRING_PROMPT,
        QR_DIALOG,
        LOCALSEND_WAITING,
        LOCALSEND_OFFER,
        LOCALSEND_BUSY,
        LOCALSEND_DONE,
        AMBIENT_SCREENSAVER
    }

    enum BackAction {
        RETURN_TO_APPEARANCE_ROW,
        CLOSE_TRAY,
        CLOSE_INPUTS,
        DECLINE,
        DISMISS_QR,
        STOP_RECEIVE,
        WAKE,
        RETURN_TO_DOCK,
        STAY
    }

    private FocusGraph() {}

    /**
     * Resolves directional movement inside a ragged matrix described by {@code widths}.
     * No wrapping: edges self-link. Vertical movement clamps column to {@code targetWidth - 1}.
     */
    static int neighbor(int[] widths, int flatIndex, int direction) {
        if (widths == null || widths.length == 0 || flatIndex < 0) return flatIndex;
        int total = 0;
        for (int w : widths) if (w > 0) total += w;
        if (total == 0) return -1;
        if (flatIndex >= total) return total - 1;

        int rowStart = 0;
        int row = -1;
        int col = 0;
        for (int r = 0; r < widths.length; r++) {
            int w = Math.max(0, widths[r]);
            if (w == 0) continue;
            if (flatIndex < rowStart + w) {
                row = r;
                col = flatIndex - rowStart;
                break;
            }
            rowStart += w;
        }
        if (row < 0) return flatIndex;
        int curWidth = widths[row];

        switch (direction) {
            case LEFT:
                return col > 0 ? flatIndex - 1 : flatIndex;
            case RIGHT:
                return col + 1 < curWidth ? flatIndex + 1 : flatIndex;
            case UP: {
                int prev = row - 1;
                while (prev >= 0 && widths[prev] <= 0) prev--;
                if (prev < 0) return flatIndex;
                int prevStart = 0;
                for (int r = 0; r < prev; r++) if (widths[r] > 0) prevStart += widths[r];
                return prevStart + Math.min(col, widths[prev] - 1);
            }
            case DOWN: {
                int next = row + 1;
                while (next < widths.length && widths[next] <= 0) next++;
                if (next >= widths.length) return flatIndex;
                int nextStart = 0;
                for (int r = 0; r < next; r++) if (widths[r] > 0) nextStart += widths[r];
                return nextStart + Math.min(col, widths[next] - 1);
            }
            default:
                return flatIndex;
        }
    }

    static int restore(String[] keys, String previous, int fallback) {
        if (keys == null || keys.length == 0) return -1;
        if (previous != null && !previous.isEmpty()) {
            for (int i = 0; i < keys.length; i++) {
                if (previous.equals(keys[i])) return i;
            }
        }
        return Math.max(0, Math.min(keys.length - 1, fallback));
    }

    /** Gate Back, Enter, numpad Enter, and D-pad Center to one fresh key-down press. */
    static boolean acceptPress(boolean down, int repeat) {
        return down && repeat == 0;
    }

    static BackAction back(Surface surface) {
        if (surface == null) return BackAction.STAY;
        return switch (surface) {
            case TRAY_APPEARANCE -> BackAction.RETURN_TO_APPEARANCE_ROW;
            case TRAY_QUICK -> BackAction.CLOSE_TRAY;
            case INPUTS_MENU -> BackAction.CLOSE_INPUTS;
            case PAIRING_PROMPT, LOCALSEND_OFFER -> BackAction.DECLINE;
            case QR_DIALOG -> BackAction.DISMISS_QR;
            case LOCALSEND_WAITING, LOCALSEND_BUSY, LOCALSEND_DONE -> BackAction.STOP_RECEIVE;
            case AMBIENT_SCREENSAVER -> BackAction.WAKE;
            case HOME_GRID -> BackAction.RETURN_TO_DOCK;
            case HOME_TOP, HOME_RECENTS, HOME_DOCK -> BackAction.STAY;
        };
    }
}
