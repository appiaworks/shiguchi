package dev.appiaworks.shiguchi.cache.store;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import reactor.core.Disposable;
import reactor.core.Disposables;
import reactor.core.scheduler.Scheduler;
import reactor.core.scheduler.Schedulers;

@DisplayName("WriteLane")
class WriteLaneTest {

    @Test
    @DisplayName("GIVEN a write that throws an Error WHEN more writes follow SHOULD complete it false and run them")
    void GIVEN_a_write_that_throws_an_error_WHEN_more_writes_follow_SHOULD_complete_it_false_and_run_them()
            throws Exception {
        StoreErrors errors = new StoreErrors("c", null);
        WriteLane lane = new WriteLane(16, errors, Schedulers.immediate(), () -> {}, () -> {
            throw new IllegalStateException("bookkeeping");
        });
        List<String> ran = new ArrayList<>();

        CompletableFuture<Boolean> broken = lane.submit(() -> {
            throw new StackOverflowError("boom");
        });
        CompletableFuture<Boolean> next = lane.submit(() -> ran.add("next"));

        assertThat(broken.get(5, TimeUnit.SECONDS)).isFalse();
        assertThat(next.get(5, TimeUnit.SECONDS)).isTrue();
        assertThat(ran).containsExactly("next");
        assertThat(errors.count("put")).isEqualTo(1);
    }

    @Test
    @DisplayName("GIVEN a scheduler that refuses the drain WHEN writes are submitted SHOULD drop them and recover")
    void GIVEN_a_scheduler_that_refuses_the_drain_WHEN_submitted_SHOULD_drop_them_and_recover() throws Exception {
        AtomicBoolean refuse = new AtomicBoolean(true);
        Scheduler flaky = new Scheduler() {
            @Override
            public Disposable schedule(Runnable task) {
                if (refuse.get()) throw new RejectedExecutionException("disposed");
                task.run();
                return Disposables.disposed();
            }

            @Override
            public Worker createWorker() {
                throw new UnsupportedOperationException();
            }
        };
        StoreErrors errors = new StoreErrors("c", null);
        WriteLane lane = new WriteLane(16, errors, flaky, () -> {}, () -> {});

        CompletableFuture<Boolean> refused = lane.submit(() -> {});

        assertThat(refused.get(5, TimeUnit.SECONDS)).isFalse();
        assertThat(errors.count("drop")).isEqualTo(1);
        assertThat(lane.pending()).isZero();

        refuse.set(false);
        List<String> ran = new ArrayList<>();
        assertThat(lane.submit(() -> ran.add("after")).get(5, TimeUnit.SECONDS)).isTrue();
        assertThat(ran).containsExactly("after");
    }
}
