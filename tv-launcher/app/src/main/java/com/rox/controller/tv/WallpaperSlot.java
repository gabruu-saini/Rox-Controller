package com.rox.controller.tv;

/**
 * Pure-Java single-owner generation and retirement state machine for Rox Studio bitmaps.
 * Guarantees discarded never-published bitmaps are disposed once, and published bitmaps are
 * NEVER explicitly recycled (letting Android reclaim them safely after display-list retirement).
 */
final class WallpaperSlot {
    enum State { EMPTY, RENDERING, PUBLISHED, DETACHED }

    interface Disposer {
        void recycleUnpublished(Object bitmap);
    }

    private final Disposer disposer;
    private State state = State.EMPTY;
    private long generation;
    private Object ownerToken;
    private Object currentKey;
    private Object published;
    private boolean hasPublished;

    WallpaperSlot(Disposer disposer) {
        this.disposer = disposer;
    }

    State state() { return state; }
    long generation() { return generation; }
    Object currentKey() { return currentKey; }
    Object published() { return published; }
    boolean hasPublished() { return hasPublished; }

    long beginRender(Object owner, Object key) {
        generation++;
        ownerToken = owner;
        currentKey = key;
        state = State.RENDERING;
        return generation;
    }

    boolean acceptRender(long gen, Object owner, Object bitmap,
                         boolean ownerAlive, boolean sourceMatches, boolean bitmapValid) {
        if (bitmap == null) {
            if (gen == generation && state == State.RENDERING) {
                state = State.EMPTY;
                currentKey = null;
            }
            return false;
        }
        boolean acceptable = ownerAlive && sourceMatches && bitmapValid
                && gen == generation && owner == ownerToken && state == State.RENDERING;
        if (!acceptable) {
            disposer.recycleUnpublished(bitmap);
            return false;
        }
        published = bitmap;
        hasPublished = true;
        state = State.PUBLISHED;
        return true;
    }

    /** Detaches published bitmap reference without calling recycle(), and invalidates pending renders. */
    void detach(Runnable clearViewsAndSample) {
        generation++;
        ownerToken = null;
        currentKey = null;
        published = null;
        hasPublished = false;
        state = State.DETACHED;
        if (clearViewsAndSample != null) clearViewsAndSample.run();
    }

    void resetEmpty() {
        generation++;
        ownerToken = null;
        currentKey = null;
        published = null;
        hasPublished = false;
        state = State.EMPTY;
    }

    /** True if a background decode captured at {@code startedEpoch} may still populate UI/caches. */
    static boolean isEpochCurrent(int startedEpoch, int currentEpoch) {
        return startedEpoch == currentEpoch;
    }

    /** Determines whether {@code onResume} needs to reload the active Rox or non-Rox wallpaper. */
    static boolean shouldReloadOnResume(boolean hasViews, boolean hasItems, boolean isRox,
                                        boolean roxActive, boolean roxHidden, boolean roxQueuedOrInFlight,
                                        boolean nonRoxHasDrawable, boolean alreadyReloaded) {
        if (!hasViews || !hasItems || alreadyReloaded) return false;
        if (isRox) {
            return !roxActive && !roxHidden && !roxQueuedOrInFlight;
        }
        return !nonRoxHasDrawable;
    }
}
