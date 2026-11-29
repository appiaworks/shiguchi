package dev.appiaworks.shiguchi.sample.enrich.kafka;

import static org.assertj.core.api.Assertions.assertThat;

import io.grpc.Status;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.ConnectException;
import java.util.List;
import java.util.concurrent.TimeoutException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class GrpcFailuresTest {

    @Test
    @DisplayName("GIVEN a transient gRPC status WHEN classified SHOULD be transient; GIVEN a permanent one SHOULD not")
    void GIVEN_grpcStatus_WHEN_classified_SHOULD_followTheCode() {
        assertThat(GrpcFailures.isTransient(Status.UNAVAILABLE.asRuntimeException())).isTrue();
        assertThat(GrpcFailures.isTransient(Status.DEADLINE_EXCEEDED.asException())).isTrue();
        assertThat(GrpcFailures.isTransient(Status.NOT_FOUND.asRuntimeException())).isFalse();
        assertThat(GrpcFailures.isTransient(Status.INVALID_ARGUMENT.asException())).isFalse();
    }

    @Test
    @DisplayName("GIVEN a timeout or an I/O error, itself or as a cause WHEN classified SHOULD be transient")
    void GIVEN_timeoutOrIoError_WHEN_classified_SHOULD_beTransient() {
        assertThat(GrpcFailures.isTransient(new TimeoutException("slow"))).isTrue();
        assertThat(GrpcFailures.isTransient(new ConnectException("refused"))).isTrue();
        assertThat(GrpcFailures.isTransient(new RuntimeException("load failed", new TimeoutException("slow"))))
                .isTrue();
        assertThat(GrpcFailures.isTransient(new IllegalStateException(
                        "wrapped", new UncheckedIOException(new IOException("reset")))))
                .isTrue();
        assertThat(GrpcFailures.isTransient(
                        new RuntimeException("wrapped", Status.UNAVAILABLE.asRuntimeException())))
                .isTrue();
    }

    @Test
    @DisplayName("GIVEN a failure with no transient cause WHEN classified SHOULD be permanent")
    void GIVEN_noTransientCause_WHEN_classified_SHOULD_bePermanent() {
        assertThat(GrpcFailures.isTransient(new IllegalArgumentException("bad record"))).isFalse();
        assertThat(GrpcFailures.isTransient(new RuntimeException("x", new NullPointerException())))
                .isFalse();
    }

    @Test
    @DisplayName("GIVEN a cause cycle or a very deep chain WHEN classified SHOULD end and look no deeper than the cap")
    void GIVEN_causeCycleOrDeepChain_WHEN_classified_SHOULD_terminate() {
        RuntimeException a = new RuntimeException("a");
        RuntimeException b = new RuntimeException("b", a);
        a.initCause(b);
        assertThat(GrpcFailures.isTransient(a)).isFalse();

        Throwable deep = new IOException("at the bottom");
        for (int i = 0; i < 100; i++) deep = new RuntimeException("level " + i, deep);
        assertThat(GrpcFailures.isTransient(deep)).isFalse();
    }

    @Test
    @DisplayName("GIVEN failures of which one is transient WHEN checked SHOULD report any transient")
    void GIVEN_mixedFailures_WHEN_checked_SHOULD_reportAnyTransient() {
        assertThat(GrpcFailures.anyTransient(
                        List.of(new IllegalArgumentException("bad"), Status.ABORTED.asRuntimeException())))
                .isTrue();
        assertThat(GrpcFailures.anyTransient(List.of(new IllegalArgumentException("bad"))))
                .isFalse();
    }
}
