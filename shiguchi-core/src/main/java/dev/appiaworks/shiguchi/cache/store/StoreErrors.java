package dev.appiaworks.shiguchi.cache.store;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BiConsumer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Counts a cache's store errors by operation and logs them at WARN, at most once a minute per cache.
 * A store error never fails a request: the caller turns it into a miss or a no-op and reports it here.
 *
 * <p>The operations are {@code get}, {@code put}, {@code decode}, {@code timeout}, {@code breaker},
 * {@code drop} (a write not made: the lane full or unschedulable, or an epoch unknown here) and
 * {@code collapse} (too many pending epoch bumps, traded for one bump of the epoch all entries carry). The listener, when set, is told of each one (the modules with Micrometer turn it
 * into {@code shiguchi.cache.store.errors{cache,op}}).
 */
public final class StoreErrors {

    /** The metric the listener is expected to publish. */
    public static final String METRIC = "shiguchi.cache.store.errors";

    private static final Logger log = LoggerFactory.getLogger(StoreErrors.class);
    private static final long WARN_INTERVAL_NANOS = TimeUnit.MINUTES.toNanos(1);

    private final String cache;
    private final BiConsumer<String, String> listener;
    private final AtomicLong total = new AtomicLong();
    private final Map<String, AtomicLong> byOp = new ConcurrentHashMap<>();
    private final AtomicLong lastWarn = new AtomicLong(System.nanoTime() - WARN_INTERVAL_NANOS);

    /**
     * @param cache the cache's name, in logs and as the metric's {@code cache} tag
     * @param listener told {@code (cache, op)} for each error; null = none
     */
    public StoreErrors(String cache, BiConsumer<String, String> listener) {
        this.cache = cache;
        this.listener = listener;
    }

    public String cache() {
        return cache;
    }

    /** Records one error of {@code op}; {@code error} may be null (a drop or a breaker skip). */
    public void record(String op, Throwable error) {
        total.incrementAndGet();
        byOp.computeIfAbsent(op, o -> new AtomicLong()).incrementAndGet();
        if (listener != null) {
            try {
                listener.accept(cache, op);
            } catch (RuntimeException ignored) {
                // a metrics failure must not turn into a request failure either
            }
        }
        long now = System.nanoTime();
        long prev = lastWarn.get();
        if (now - prev >= WARN_INTERVAL_NANOS && lastWarn.compareAndSet(prev, now)) {
            log.warn(
                    "Cache {}: store {} failed; serving without the cache (logged at most once a minute)",
                    cache,
                    op,
                    error);
        }
    }

    /** Errors so far, all operations. */
    public long total() {
        return total.get();
    }

    /** Errors so far of one operation. */
    public long count(String op) {
        AtomicLong n = byOp.get(op);
        return n == null ? 0 : n.get();
    }
}
