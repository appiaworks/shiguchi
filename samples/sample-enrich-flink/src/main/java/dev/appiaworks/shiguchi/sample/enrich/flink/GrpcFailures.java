package dev.appiaworks.shiguchi.sample.enrich.flink;

import io.grpc.Status;
import io.grpc.StatusException;
import io.grpc.StatusRuntimeException;
import java.io.IOException;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeoutException;

/**
 * Sorts enrichment failures into transient ones (the backend is down, overloaded or slow: retry the
 * batch) and permanent ones (the record itself is the problem: dead-letter it). A failure is
 * transient when it, or one of its causes, is a gRPC status in {@link #TRANSIENT}, a {@link
 * TimeoutException} or an {@link IOException} (a refused or reset connection); anything else is
 * permanent.
 */
final class GrpcFailures {

    /** Codes that say "try again later", not "this record is bad". */
    static final Set<Status.Code> TRANSIENT = Set.of(
            Status.Code.UNAVAILABLE,
            Status.Code.DEADLINE_EXCEEDED,
            Status.Code.RESOURCE_EXHAUSTED,
            Status.Code.ABORTED);

    /** How deep the cause chain is followed. */
    private static final int MAX_DEPTH = 16;

    private GrpcFailures() {}

    /**
     * True when {@code failure}, or one of its causes (at most {@link #MAX_DEPTH} deep, each visited
     * once, so a cause cycle ends), is transient.
     */
    static boolean isTransient(Throwable failure) {
        Set<Throwable> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        for (Throwable t = failure; t != null && seen.size() < MAX_DEPTH && seen.add(t); t = t.getCause()) {
            if (t instanceof TimeoutException || t instanceof IOException) return true;
            if (t instanceof StatusRuntimeException e && TRANSIENT.contains(e.getStatus().getCode())) return true;
            if (t instanceof StatusException e && TRANSIENT.contains(e.getStatus().getCode())) return true;
        }
        return false;
    }

    /** True when any of {@code failures} {@link #isTransient is transient}. */
    static boolean anyTransient(List<? extends Throwable> failures) {
        for (Throwable failure : failures) {
            if (isTransient(failure)) return true;
        }
        return false;
    }
}
