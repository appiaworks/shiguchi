package dev.appiaworks.shiguchi.logging;

import java.time.Duration;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;
import org.slf4j.Logger;

/**
 * Bounds a WARN that a request can trigger, so that an outage or a hostile client cannot flood the log. The first
 * {@code burst} calls in each window are logged as they are; further ones go to DEBUG, and the first WARN of a
 * later window is preceded by a line saying how many were suppressed.
 */
public final class LogThrottle {

    private static final int DEFAULT_BURST = 10;
    private static final Duration DEFAULT_WINDOW = Duration.ofMinutes(1);

    private final int burst;
    private final long windowNanos;
    private final LongSupplier nanoTime;
    private long windowStart;
    private int admitted;
    private long suppressed;

    /** Ten lines a minute. */
    public LogThrottle() {
        this(DEFAULT_BURST, DEFAULT_WINDOW);
    }

    public LogThrottle(int burst, Duration window) {
        this(burst, window, System::nanoTime);
    }

    LogThrottle(int burst, Duration window, LongSupplier nanoTime) {
        this.burst = burst;
        this.windowNanos = TimeUnit.NANOSECONDS.convert(window);
        this.nanoTime = nanoTime;
        this.windowStart = nanoTime.getAsLong();
    }

    /** Logs at WARN while within the limit, else at DEBUG. A trailing throwable in {@code args} is kept. */
    public void warn(Logger log, String format, Object... args) {
        long skipped = acquire();
        if (skipped < 0) {
            log.debug(format, args);
            return;
        }
        if (skipped > 0) {
            log.warn("Suppressed {} earlier warnings from this source", skipped);
        }
        log.warn(format, args);
    }

    /** -1 to suppress, else the number suppressed and not yet reported. */
    private synchronized long acquire() {
        long now = nanoTime.getAsLong();
        if (now - windowStart >= windowNanos) {
            windowStart = now;
            admitted = 0;
        }
        if (admitted >= burst) {
            suppressed++;
            return -1;
        }
        admitted++;
        long skipped = suppressed;
        suppressed = 0;
        return skipped;
    }
}
