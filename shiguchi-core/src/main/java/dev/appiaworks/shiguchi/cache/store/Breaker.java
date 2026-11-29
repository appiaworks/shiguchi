package dev.appiaworks.shiguchi.cache.store;

import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;

/**
 * Skips a store for a while after consecutive failures, so a down backend costs no timeouts.
 *
 * <p>Closed, it counts consecutive failures; a success resets the count. At {@link #THRESHOLD} it
 * opens for {@link #OPEN_MILLIS}, refusing every call. Then it lets exactly one call through, the
 * probe, and refuses the others until the probe is resolved: by the first success or failure reported
 * after the probe was admitted (a read reports when it answers or times out, a write when the lane
 * ran it). A success closes it; a failure opens it again for another {@link #OPEN_MILLIS}. Reports
 * that arrive while it is open are ignored, so a write queued before it opened cannot close it. A
 * probe that never reports (dropped before it ran) is replaced after {@link #OPEN_MILLIS}.
 */
final class Breaker {

    static final int THRESHOLD = 5;
    static final long OPEN_MILLIS = 5_000;

    private static final long CLOSED = Long.MIN_VALUE;

    private final LongSupplier clock;
    private final AtomicInteger consecutive = new AtomicInteger();
    /** {@link #CLOSED}, or until when it stays open; past it, half open. */
    private final AtomicLong openUntil = new AtomicLong(CLOSED);
    /** When the current probe was admitted, or {@link #CLOSED} when none is out. */
    private final AtomicLong probeSince = new AtomicLong(CLOSED);

    Breaker(LongSupplier clock) {
        this.clock = clock;
    }

    /** Whether the store may be called now; in half open, true for the probe only. */
    boolean allow() {
        long until = openUntil.get();
        if (until == CLOSED) return true;
        long now = clock.getAsLong();
        if (now < until) return false;
        long probe = probeSince.get();
        if (probe != CLOSED && now - probe < OPEN_MILLIS) return false;
        return probeSince.compareAndSet(probe, now);
    }

    void success() {
        if (openUntil.get() == CLOSED) {
            consecutive.set(0);
            return;
        }
        if (probeSince.get() == CLOSED) return; // open: a late report of a call admitted before
        consecutive.set(0);
        probeSince.set(CLOSED);
        openUntil.set(CLOSED);
    }

    void failure() {
        if (openUntil.get() == CLOSED) {
            if (consecutive.incrementAndGet() >= THRESHOLD) {
                consecutive.set(0);
                open();
            }
            return;
        }
        long probe = probeSince.get();
        if (probe == CLOSED) return; // open: already counted
        open(); // first, so no second probe slips in between
        probeSince.compareAndSet(probe, CLOSED);
    }

    private void open() {
        openUntil.set(clock.getAsLong() + OPEN_MILLIS);
    }
}
