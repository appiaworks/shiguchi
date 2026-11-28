package dev.appiaworks.shiguchi.cache.store;

import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;

/** Skips a store for a while after consecutive failures, so a down backend costs no timeouts. */
final class Breaker {

    static final int THRESHOLD = 5;
    static final long OPEN_MILLIS = 5_000;

    private final LongSupplier clock;
    private final AtomicInteger consecutive = new AtomicInteger();
    private final AtomicLong openUntil = new AtomicLong(Long.MIN_VALUE);

    Breaker(LongSupplier clock) {
        this.clock = clock;
    }

    /** Whether the store may be called now. */
    boolean allow() {
        return clock.getAsLong() >= openUntil.get();
    }

    void success() {
        consecutive.set(0);
    }

    void failure() {
        if (consecutive.incrementAndGet() >= THRESHOLD) {
            consecutive.set(0);
            openUntil.set(clock.getAsLong() + OPEN_MILLIS);
        }
    }
}
