package com.rox.controller.tv;

/** Monotonic deadlines. Discovery traffic cannot extend a receive window. */
final class ReceiveWindow {
    private long deadline;
    private boolean complete, closed;

    ReceiveWindow(long now) { activity(now); }

    synchronized void activity(long now) {
        if (!complete && !closed) deadline = now + LocalSendProtocol.IDLE_MS;
    }

    synchronized void complete(long now) {
        complete = true;
        deadline = now + LocalSendProtocol.GRACE_MS;
    }

    synchronized boolean expired(long now) { return closed || now >= deadline; }
    synchronized boolean complete() { return complete; }
    synchronized void close() { closed = true; }
}
