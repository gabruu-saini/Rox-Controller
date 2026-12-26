package com.rox.controller.tv;

/** Pure monotonic state. No alarm, service, overlay permission or background work. */
final class InactivityTimer {
    private boolean foreground, showing;
    private int seconds, swallowed = -1;
    private long deadline;

    void resume(int timeout, long now) {
        foreground = true;
        configure(timeout, now);
    }

    void configure(int timeout, long now) {
        seconds = timeout;
        showing = false;
        reset(now);
    }

    void pause() {
        foreground = showing = false;
        deadline = 0;
        swallowed = -1;
    }

    void reset(long now) {
        if (!showing) deadline = foreground && seconds > 0 ? now + seconds * 1000L : 0;
    }

    boolean due(long now) {
        if (deadline == 0 || now < deadline || !foreground) return false;
        deadline = 0;
        showing = true;
        return true;
    }

    boolean key(int code, boolean up, boolean repeat, long now) {
        if (showing) {
            showing = false;
            swallowed = up ? -1 : code;
            reset(now);
            return true;
        }
        reset(now);
        if (code != swallowed) return false;
        if (up) swallowed = -1;
        else if (!repeat) {
            // Some remotes lose an UP on disconnect. Do not eat the next fresh press.
            swallowed = -1;
            return false;
        }
        return true;
    }

    boolean showing() { return showing; }
    long deadline() { return deadline; }
}
