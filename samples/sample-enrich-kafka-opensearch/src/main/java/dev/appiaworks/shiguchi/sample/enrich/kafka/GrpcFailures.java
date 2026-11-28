package dev.appiaworks.shiguchi.sample.enrich.kafka;

import io.grpc.Status;
import java.util.List;
import java.util.Set;

/**
 * Sorts enrichment failures into transient ones (the backend is down, overloaded or slow: retry the
 * batch) and permanent ones (the record itself is the problem: dead-letter it). Only the gRPC status
 * decides; a failure with no status is permanent.
 */
final class GrpcFailures {

    /** Codes that say "try again later", not "this record is bad". */
    static final Set<Status.Code> TRANSIENT = Set.of(
            Status.Code.UNAVAILABLE,
            Status.Code.DEADLINE_EXCEEDED,
            Status.Code.RESOURCE_EXHAUSTED,
            Status.Code.ABORTED);

    private GrpcFailures() {}

    /** True when {@code failure}, or one of its causes, carries a {@link #TRANSIENT} status. */
    static boolean isTransient(Throwable failure) {
        return TRANSIENT.contains(Status.fromThrowable(failure).getCode());
    }

    /** True when any of {@code failures} {@link #isTransient is transient}. */
    static boolean anyTransient(List<? extends Throwable> failures) {
        for (Throwable failure : failures) {
            if (isTransient(failure)) return true;
        }
        return false;
    }
}
