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

    /** Process-wide setting that instances made with the no-arg constructor follow. Replaced whole, never mutated. */
    private record Settings(boolean enabled, int burst, long windowNanos) {}

    private static volatile Settings shared = new Settings(true, DEFAULT_BURST, DEFAULT_WINDOW.toNanos());

    /**
     * Sets the limit that every {@code new LogThrottle()} follows, existing instances included. {@code enabled=false}
     * logs every WARN. Instances made with an explicit burst and window keep their own values.
     */
    public static void configure(boolean enabled, int burst, Duration window) {
        if (burst < 1) {
            throw new IllegalArgumentException("burst must be at least 1");
        }
        if (window == null || window.isZero() || window.isNegative()) {
            throw new IllegalArgumentException("window must be positive");
        }
        shared = new Settings(enabled, burst, TimeUnit.NANOSECONDS.convert(window));
    }

    private final boolean followsShared;
    private final int burst;
    private final long windowNanos;
    private final LongSupplier nanoTime;
    private long windowStart;
    private int admitted;
    private long suppressed;

    /** Follows the process-wide setting: ten lines a minute unless {@link #configure} changed it. */
    public LogThrottle() {
        this.followsShared = true;
        this.burst = DEFAULT_BURST;
        this.windowNanos = DEFAULT_WINDOW.toNanos();
        this.nanoTime = System::nanoTime;
        this.windowStart = nanoTime.getAsLong();
    }

    public LogThrottle(int burst, Duration window) {
        this(burst, window, System::nanoTime);
    }

    LogThrottle(int burst, Duration window, LongSupplier nanoTime) {
        this.followsShared = false;
        this.burst = burst;
        this.windowNanos = TimeUnit.NANOSECONDS.convert(window);
        this.nanoTime = nanoTime;
        this.windowStart = nanoTime.getAsLong();
    }

    /** Logs at WARN while within the limit, else at DEBUG. A trailing throwable in {@code args} is kept. */
    public void warn(Logger log, String format, Object... args) {
        Settings settings = followsShared ? shared : null;
        if (settings != null && !settings.enabled()) {
            log.warn(format, args);
            return;
        }
        long skipped =
                settings != null ? acquire(settings.burst(), settings.windowNanos()) : acquire(burst, windowNanos);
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
    private synchronized long acquire(int burst, long windowNanos) {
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
