package dev.appiaworks.shiguchi.cache.store;

import java.util.Queue;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;
import reactor.core.scheduler.Scheduler;
import reactor.core.scheduler.Schedulers;

/**
 * One store's writes, in call order: a bounded queue drained by a single worker on a blocking-capable
 * scheduler, which calls the cache's blocking {@code put} and {@code evict}. When the queue is full
 * the newest write is dropped and counted ({@code drop}); a write that throws is counted
 * ({@code put}). Nothing waits for a backend acknowledgement.
 */
public final class WriteLane {

    /** How many writes may wait. */
    public static final int CAPACITY = 10_000;

    /** A write, and what to tell when it ran: true when it was handed to the cache, false when not. */
    private record Task(Write write, CompletableFuture<Boolean> done) {}

    /** A blocking cache write. */
    @FunctionalInterface
    public interface Write {
        void run() throws Exception;
    }

    private final Queue<Task> queue;
    private final StoreErrors errors;
    private final Scheduler scheduler;
    private final Runnable onSuccess;
    private final Runnable onFailure;
    private final AtomicInteger wip = new AtomicInteger();

    /**
     * @param onSuccess called after each write that did not throw (the store's breaker resets)
     * @param onFailure called after each write that threw (the store's breaker counts it)
     */
    public WriteLane(int capacity, StoreErrors errors, Scheduler scheduler, Runnable onSuccess, Runnable onFailure) {
        this.queue = new ArrayBlockingQueue<>(capacity);
        this.errors = errors;
        this.scheduler = scheduler;
        this.onSuccess = onSuccess;
        this.onFailure = onFailure;
    }

    public WriteLane(StoreErrors errors) {
        this(CAPACITY, errors, Schedulers.boundedElastic(), () -> {}, () -> {});
    }

    /** Enqueues {@code write}; the future completes once it ran. False at once when the lane is full. */
    public CompletableFuture<Boolean> submit(Write write) {
        CompletableFuture<Boolean> done = new CompletableFuture<>();
        if (!queue.offer(new Task(write, done))) {
            errors.record("drop", null);
            done.complete(false);
            return done;
        }
        if (wip.getAndIncrement() == 0) scheduler.schedule(this::drain);
        return done;
    }

    /** Writes waiting, for tests and stats. */
    public int pending() {
        return queue.size();
    }

    private void drain() {
        int missed = 1;
        do {
            Task task;
            while ((task = queue.poll()) != null) {
                boolean ok;
                try {
                    task.write().run();
                    ok = true;
                } catch (Exception | LinkageError e) {
                    errors.record("put", e);
                    ok = false;
                }
                try {
                    (ok ? onSuccess : onFailure).run();
                } catch (RuntimeException ignored) {
                    // bookkeeping must not stop the lane
                }
                task.done().complete(ok);
            }
            missed = wip.addAndGet(-missed);
        } while (missed != 0);
    }
}
