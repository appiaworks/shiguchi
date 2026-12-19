package dev.appiaworks.shiguchi.graphql;

import dev.appiaworks.shiguchi.config.GraphQlConfig;
import dev.appiaworks.shiguchi.routing.GrpcRouteRegistry;
import dev.appiaworks.shiguchi.routing.RouteDefinition;
import dev.appiaworks.shiguchi.routing.RouteDefinition.GraphQlOperationType;
import graphql.ExecutionResult;
import graphql.ExecutionResultImpl;
import io.grpc.MethodDescriptor;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.net.URI;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.openjdk.jmh.annotations.AuxCounters;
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
import org.openjdk.jmh.annotations.Threads;
import org.openjdk.jmh.annotations.Warmup;
import org.springframework.graphql.server.WebGraphQlInterceptor;
import org.springframework.graphql.server.WebGraphQlRequest;
import org.springframework.graphql.server.WebGraphQlResponse;
import org.springframework.graphql.support.DefaultExecutionGraphQlResponse;
import org.springframework.http.HttpHeaders;
import org.springframework.util.LinkedMultiValueMap;
import reactor.core.publisher.Mono;

/**
 * The GraphQL response cache with the in-memory provider: a hit and a miss of a lone caller through
 * the interceptor, storing a list response of {@code items} objects, and the eviction a mutation
 * runs over {@code entries} entries of other services. The engine is a stub that answers at once,
 * so a miss measures the cache's own work.
 *
 * <p>{@code concurrentMiss} is the exception: {@value #CALLERS} threads ask for the same new key
 * while the stub takes a millisecond. Its time is mostly that millisecond; what it shows is {@code
 * executions} against {@code queries}, the share of queries that reached the engine.
 */
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.MICROSECONDS)
@Warmup(iterations = 3, time = 3)
@Measurement(iterations = 5, time = 3)
@Fork(1)
public class GraphQlResponseCacheBenchmark {

    private static final int CALLERS = 8;

    private static final String QUERY = "query Item($id: String!) { item(id: $id) { id name } }";

    private static GrpcRouteRegistry registry() {
        RouteDefinition route = RouteDefinition.builder(
                        "bench.Store", "GetItem", MethodDescriptor.MethodType.UNARY, "localhost:1")
                .graphQl("item", GraphQlOperationType.QUERY)
                .cacheTtlSeconds(3600)
                .build();
        return new GrpcRouteRegistry() {
            @Override
            public List<RouteDefinition> findByGraphQlName(String operationName) {
                return List.of(route);
            }
        };
    }

    private static GraphQlResponseCache cache(long maxEntries) {
        GraphQlConfig.ResponseCacheConfig config = new GraphQlConfig.ResponseCacheConfig();
        config.setEnabled(true);
        config.setMaxEntries(maxEntries);
        return new GraphQlResponseCache(config, registry(), new SimpleMeterRegistry(), Clock.systemUTC());
    }

    private static ExecutionResult list(int items) {
        List<Map<String, Object>> list = new ArrayList<>(items);
        for (int i = 0; i < items; i++) {
            list.add(Map.of(
                    "id", "item-" + i,
                    "name", "A reasonably ordinary item name " + i,
                    "price", 100 + i,
                    "available", true));
        }
        return ExecutionResultImpl.newExecutionResult()
                .data(Map.of("item", list))
                .build();
    }

    private static WebGraphQlRequest request(String id) {
        return new WebGraphQlRequest(
                URI.create("http://gw/graphql"),
                new HttpHeaders(),
                new LinkedMultiValueMap<>(),
                null,
                Map.of(),
                Map.of("query", QUERY, "variables", Map.of("id", id)),
                "1",
                Locale.ENGLISH);
    }

    /** The interceptor over a stub engine, with one entry already cached. */
    @State(Scope.Thread)
    public static class Intercepted {
        private GraphQlResponseCacheInterceptor interceptor;
        private WebGraphQlInterceptor.Chain chain;
        private WebGraphQlRequest cached;
        private long next;

        @Setup
        public void setUp() {
            interceptor = new GraphQlResponseCacheInterceptor(cache(2000));
            ExecutionResult result = list(10);
            chain = request -> Mono.fromSupplier(() ->
                    new WebGraphQlResponse(new DefaultExecutionGraphQlResponse(request.toExecutionInput(), result)));
            cached = request("cached");
            interceptor.intercept(cached, chain).block();
        }
    }

    @State(Scope.Thread)
    public static class Stored {
        @Param({"10", "1000"})
        public int items;

        private GraphQlResponseCache cache;
        private GraphQlResponseCache.Plan plan;
        private GraphQlResponseCache.Lookup lookup;
        private ExecutionResult result;

        @Setup
        public void setUp() {
            cache = cache(2000);
            plan = cache.plan(QUERY, null);
            lookup = cache.lookup("key", plan).block();
            result = list(items);
        }
    }

    @State(Scope.Thread)
    public static class Filled {
        @Param({"2000", "20000"})
        public int entries;

        private GraphQlResponseCache cache;

        @Setup
        public void setUp() {
            cache = cache(entries);
            GraphQlResponseCache.Plan plan = cache.plan(QUERY, null);
            ExecutionResult result = list(1);
            for (int i = 0; i < entries; i++) {
                cache.store(cache.lookup("key-" + i, plan).block(), result, plan);
            }
        }
    }

    /** An empty cache; each invocation stores {@code matching} entries of the query's own services. */
    @State(Scope.Thread)
    public static class Refilled {
        @Param({"10", "1000"})
        public int matching;

        private GraphQlResponseCache cache;
        private GraphQlResponseCache.Plan plan;
        private ExecutionResult result;
        private long round;

        @Setup
        public void setUp() {
            cache = cache(2000);
            plan = cache.plan(QUERY, null);
            result = list(1);
        }

        void fill() {
            for (int i = 0; i < matching; i++) {
                cache.store(cache.lookup("key-" + round + "-" + i, plan).block(), result, plan);
            }
            round++;
        }
    }

    /** One interceptor for all callers; consecutive tickets share a key. */
    @State(Scope.Benchmark)
    public static class Shared {
        private final AtomicLong tickets = new AtomicLong();
        private GraphQlResponseCacheInterceptor interceptor;
        private ExecutionResult result;

        @Setup
        public void setUp() {
            interceptor = new GraphQlResponseCacheInterceptor(cache(2000));
            result = list(10);
        }
    }

    /** One caller's engine stub and its counts, reported summed over the callers. */
    @AuxCounters(AuxCounters.Type.EVENTS)
    @State(Scope.Thread)
    public static class Caller {
        public long queries;
        public long executions;

        private WebGraphQlInterceptor.Chain chain;

        @Setup
        public void setUp(Shared shared) {
            chain = request -> {
                executions++;
                return Mono.delay(Duration.ofMillis(1))
                        .map(tick -> new WebGraphQlResponse(
                                new DefaultExecutionGraphQlResponse(request.toExecutionInput(), shared.result)));
            };
        }
    }

    @Benchmark
    @Threads(CALLERS)
    public WebGraphQlResponse concurrentMiss(Shared shared, Caller caller) {
        caller.queries++;
        String key = "shared-" + shared.tickets.getAndIncrement() / CALLERS;
        return shared.interceptor.intercept(request(key), caller.chain).block();
    }

    @Benchmark
    public WebGraphQlResponse hit(Intercepted state) {
        return state.interceptor.intercept(state.cached, state.chain).block();
    }

    /** A new key each time: lookup, execution, store. */
    @Benchmark
    public WebGraphQlResponse miss(Intercepted state) {
        return state.interceptor
                .intercept(request("miss-" + state.next++), state.chain)
                .block();
    }

    @Benchmark
    public boolean store(Stored state) {
        return state.cache.store(state.lookup, state.result, state.plan);
    }

    @Benchmark
    public void evictUnrelatedService(Filled state) {
        state.cache.evictServices(Set.of("bench.Other"));
    }

    /** Baseline for {@link #refillAndEvict}: the same stores, no eviction. */
    @Benchmark
    public void refillOnly(Refilled state) {
        state.fill();
        state.cache.invalidateAll();
    }

    /** Stores {@code matching} entries then evicts them by service; subtract {@link #refillOnly}. */
    @Benchmark
    public void refillAndEvict(Refilled state) {
        state.fill();
        state.cache.evictServices(state.plan.services());
    }
}
