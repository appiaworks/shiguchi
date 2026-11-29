package dev.appiaworks.shiguchi.cache.store;

import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;

/**
 * Write generations: a per-instance hybrid logical clock, {@code max(nowMillis, last + 1)}.
 *
 * <p>Every value it hands out is larger than the one before, so two writes on one instance are
 * always ordered, and values stay close to wall-clock milliseconds, so writes on two instances can be
 * compared within a skew allowance.
 */
public final class GenerationClock {

    private final LongSupplier millis;
    private final AtomicLong last = new AtomicLong();

    public GenerationClock() {
        this(System::currentTimeMillis);
    }

    /** Test seam: an injectable wall clock in milliseconds. */
    public GenerationClock(LongSupplier millis) {
        this.millis = millis;
    }

    /** The next generation, larger than every one handed out before. */
    public long next() {
        long now = millis.getAsLong();
        return last.updateAndGet(prev -> Math.max(now, prev + 1));
    }
}
