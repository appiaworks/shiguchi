package dev.appiaworks.shiguchi.cursus;

import java.util.concurrent.atomic.AtomicIntegerArray;

/**
 * Decides when an append to a topic should also trim its history: every {@code every}-th append
 * counted on a fixed array of striped counters, so memory stays constant however many topics are
 * ever appended to (one per user is common). Topics that share a stripe share a count, so a quiet
 * topic is trimmed a little less often than its own appends say and a busy neighbour trims it
 * sooner; the history size stays a soft bound either way. Internal to the engines; not an API.
 */
public final class TrimCadence {

    static final int STRIPES = 256;

    private final AtomicIntegerArray counters = new AtomicIntegerArray(STRIPES);

    /** Counts one append to {@code topic}; true when it is the {@code every}-th on its stripe (the count then restarts). */
    public boolean due(Topic topic, int every) {
        int stripe = (topic.hashCode() * 0x9E3779B9 >>> 24) & (STRIPES - 1);
        if (counters.incrementAndGet(stripe) < Math.max(1, every)) return false;
        counters.set(stripe, 0);
        return true;
    }
}
