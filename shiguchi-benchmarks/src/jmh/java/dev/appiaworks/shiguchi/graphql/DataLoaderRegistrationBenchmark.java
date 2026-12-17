package dev.appiaworks.shiguchi.graphql;

import graphql.GraphQLContext;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import org.dataloader.registries.DispatchPredicate;
import org.dataloader.registries.ScheduledDataLoaderRegistry;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Fork;
import org.openjdk.jmh.annotations.Measurement;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Param;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.TearDown;
import org.openjdk.jmh.annotations.Warmup;
import reactor.core.publisher.Mono;

/**
 * What one request pays for the gateway's DataLoaders before any field asks for one: a request
 * registry, then every registered type's loader added to it. {@code types=0} is the registry alone.
 */
@State(Scope.Benchmark)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.MICROSECONDS)
@Warmup(iterations = 3, time = 1)
@Measurement(iterations = 5, time = 1)
@Fork(1)
public class DataLoaderRegistrationBenchmark {

    @Param({"0", "10", "50", "200"})
    public int types;

    private final GraphQLContext context = GraphQLContext.newContext().build();
    private GatewayBatchLoaderRegistry loaders;
    private ScheduledExecutorService scheduler;

    @Setup
    public void setup() {
        scheduler = Executors.newSingleThreadScheduledExecutor();
        loaders = new GatewayBatchLoaderRegistry();
        for (int i = 0; i < types; i++) {
            loaders.<String, Object>forName("Type" + i).registerMappedBatchLoader((keys, env) -> Mono.just(Map.of()));
        }
        int registered = register().getKeys().size();
        if (registered != types) {
            throw new IllegalStateException("registered " + registered + " loaders, expected " + types);
        }
    }

    @TearDown
    public void tearDown() {
        scheduler.shutdownNow();
    }

    @Benchmark
    public ScheduledDataLoaderRegistry register() {
        ScheduledDataLoaderRegistry registry = ScheduledDataLoaderRegistry.newScheduledRegistry()
                .scheduledExecutorService(scheduler)
                .dispatchPredicate(DispatchPredicate.DISPATCH_NEVER)
                .build();
        loaders.registerDataLoaders(registry, context);
        return registry;
    }
}
