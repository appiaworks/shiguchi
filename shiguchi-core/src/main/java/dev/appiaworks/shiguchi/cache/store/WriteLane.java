package dev.appiaworks.shiguchi.cache.store;

import java.util.Queue;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import reactor.core.scheduler.Scheduler;
import reactor.core.scheduler.Schedulers;

/**
 * One store's writes, in call order: a bounded queue drained by a single worker on a blocking-capable
 * scheduler, which calls the cache's blocking {@code put} and {@code evict}. When the queue is full
 * the newest write is dropped and counted ({@code drop}); a write that throws is counted
 * ({@code put}). Nothing waits for a backend acknowledgement.
 *
 * <p>A write's future completes on the lane thread; callers that continue on it must hop off first
 * (the store's {@code Mono}s publish on {@link Schedulers#parallel()}), or one slow subscriber would
 * hold every later write. Nothing a write or its bookkeeping throws, an {@link Error} included, stops
 * the lane, and when the scheduler refuses the drain the queued writes are completed as dropped.
 */
public final class WriteLane {

    private static final Logger log = LoggerFactory.getLogger(WriteLane.class);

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
        if (wip.getAndIncrement() == 0) schedule();
        return done;
    }

    /** Writes waiting, for tests and stats. */
    public int pending() {
        return queue.size();
    }

    private void schedule() {
        try {
            scheduler.schedule(this::drain);
        } catch (RuntimeException | Error e) {
            // RejectedExecutionException (a disposed or saturated scheduler) or worse: nothing will
            // drain what is queued, so fail it now and let the next submit try to schedule again.
            log.warn("Cache {}: write lane could not be scheduled; dropping queued writes", errors.cache(), e);
            int missed = wip.get();
            do {
                Task task;
                while ((task = queue.poll()) != null) {
                    errors.record("drop", e);
                    task.done().complete(false);
                }
                missed = wip.addAndGet(-missed);
            } while (missed != 0);
        }
    }

    private void drain() {
        int missed = 1;
        do {
            Task task;
            while ((task = queue.poll()) != null) {
                run(task);
            }
            missed = wip.addAndGet(-missed);
        } while (missed != 0);
    }

    private void run(Task task) {
        boolean ok = false;
        try {
            task.write().run();
            ok = true;
        } catch (Throwable e) {
            errors.record("put", e);
        } finally {
            try {
                (ok ? onSuccess : onFailure).run();
            } catch (Throwable ignored) {
                // bookkeeping must not stop the lane
            }
            task.done().complete(ok);
        }
    }
}
