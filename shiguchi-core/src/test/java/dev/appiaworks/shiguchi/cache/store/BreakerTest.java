package dev.appiaworks.shiguchi.cache.store;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

@DisplayName("Breaker")
class BreakerTest {

    private final AtomicLong now = new AtomicLong(1_000_000L);
    private final Breaker breaker = new Breaker(now::get);

    private void open() {
        for (int i = 0; i < Breaker.THRESHOLD; i++) breaker.failure();
        assertThat(breaker.allow()).isFalse();
    }

    @Test
    @DisplayName("GIVEN an open breaker past its delay WHEN calls arrive SHOULD let exactly one probe through")
    void GIVEN_an_open_breaker_past_its_delay_WHEN_calls_arrive_SHOULD_let_exactly_one_probe_through() {
        open();
        now.addAndGet(Breaker.OPEN_MILLIS);

        assertThat(breaker.allow()).as("the probe").isTrue();
        assertThat(breaker.allow()).as("a second call while the probe is out").isFalse();
        assertThat(breaker.allow()).isFalse();

        breaker.success();
        assertThat(breaker.allow()).as("closed by the probe's success").isTrue();
        assertThat(breaker.allow()).isTrue();
    }

    @Test
    @DisplayName("GIVEN a probe that fails WHEN calls arrive SHOULD stay open for another delay")
    void GIVEN_a_probe_that_fails_WHEN_calls_arrive_SHOULD_stay_open_for_another_delay() {
        open();
        now.addAndGet(Breaker.OPEN_MILLIS);
        assertThat(breaker.allow()).isTrue();

        breaker.failure();

        assertThat(breaker.allow()).isFalse();
        now.addAndGet(Breaker.OPEN_MILLIS - 1);
        assertThat(breaker.allow()).isFalse();
        now.addAndGet(1);
        assertThat(breaker.allow()).as("the next probe").isTrue();
    }

    @Test
    @DisplayName("GIVEN an open breaker WHEN successes of earlier calls arrive SHOULD stay open")
    void GIVEN_an_open_breaker_WHEN_successes_of_earlier_calls_arrive_SHOULD_stay_open() {
        open();

        breaker.success();
        breaker.success();

        assertThat(breaker.allow())
                .as("no probe was out: the successes are ignored")
                .isFalse();
        now.addAndGet(Breaker.OPEN_MILLIS);
        assertThat(breaker.allow()).isTrue();
        assertThat(breaker.allow()).isFalse();
    }

    @Test
    @DisplayName("GIVEN a probe that never reports WHEN another delay passes SHOULD admit a new probe")
    void GIVEN_a_probe_that_never_reports_WHEN_another_delay_passes_SHOULD_admit_a_new_probe() {
        open();
        now.addAndGet(Breaker.OPEN_MILLIS);
        assertThat(breaker.allow()).isTrue();

        now.addAndGet(Breaker.OPEN_MILLIS - 1);
        assertThat(breaker.allow()).isFalse();
        now.addAndGet(1);
        assertThat(breaker.allow()).isTrue();
        assertThat(breaker.allow()).isFalse();
    }

    @Test
    @DisplayName("GIVEN a closed breaker WHEN failures are interleaved with successes SHOULD not open")
    void GIVEN_a_closed_breaker_WHEN_failures_interleave_with_successes_SHOULD_not_open() {
        for (int round = 0; round < 3; round++) {
            for (int i = 0; i < Breaker.THRESHOLD - 1; i++) breaker.failure();
            breaker.success();
        }

        assertThat(breaker.allow()).isTrue();
    }
}
