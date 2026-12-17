package dev.appiaworks.shiguchi.gateway;

import java.util.concurrent.TimeUnit;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.CompilerControl;
import org.openjdk.jmh.annotations.Fork;
import org.openjdk.jmh.annotations.Measurement;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Param;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.Warmup;

/**
 * What refusing a bad request costs in exceptions: a malformed gRPC-Web frame and an oversized body, thrown under
 * {@code depth} frames of stack (a reactive chain is deep) and caught at the bottom.
 */
@State(Scope.Benchmark)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.MICROSECONDS)
@Warmup(iterations = 3, time = 2)
@Measurement(iterations = 5, time = 2)
@Fork(1)
public class RefusalExceptionBenchmark {

    @Param({"10", "100"})
    public int depth;

    private final byte[] shortFrame = {0, 0};

    @Benchmark
    public Object malformedFrame() {
        try {
            return decode(depth);
        } catch (RuntimeException e) {
            return e;
        }
    }

    @Benchmark
    public Object payloadTooLarge() {
        try {
            return refuse(depth);
        } catch (RuntimeException e) {
            return e;
        }
    }

    @CompilerControl(CompilerControl.Mode.DONT_INLINE)
    private Object decode(int remaining) {
        return remaining > 0 ? decode(remaining - 1) : GrpcWebFrames.requestMessage(shortFrame, false);
    }

    @CompilerControl(CompilerControl.Mode.DONT_INLINE)
    private Object refuse(int remaining) {
        if (remaining > 0) {
            return refuse(remaining - 1);
        }
        throw new ShiguchiFilter.PayloadTooLargeException(2_000_000, 1_000_000);
    }
}
