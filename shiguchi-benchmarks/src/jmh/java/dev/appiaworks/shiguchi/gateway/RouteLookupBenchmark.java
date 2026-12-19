package dev.appiaworks.shiguchi.gateway;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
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
import org.openjdk.jmh.annotations.Warmup;
import org.springframework.cloud.gateway.config.GlobalCorsProperties;
import org.springframework.cloud.gateway.handler.AsyncPredicate;
import org.springframework.cloud.gateway.handler.FilteringWebHandler;
import org.springframework.cloud.gateway.handler.predicate.MethodRoutePredicateFactory;
import org.springframework.cloud.gateway.handler.predicate.PathRoutePredicateFactory;
import org.springframework.cloud.gateway.route.Route;
import org.springframework.cloud.gateway.route.RouteLocator;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Flux;

/**
 * The route lookup alone, without a server: {@code routes} gateway routes written the way
 * {@link ScgRouteRegistrar} writes them (a Path predicate ANDed with a Method predicate, half with a
 * path variable), and a request that matches the LAST one, which is the worst case for a linear
 * scan. {@code miss} is a path no route matches (a 404), which scans them all.
 *
 * <p>Lives in the gateway package because the mapping and the registrar's metadata key are
 * package-private.
 */
@BenchmarkMode(Mode.Throughput)
@OutputTimeUnit(TimeUnit.MICROSECONDS)
@Warmup(iterations = 3, time = 1)
@Measurement(iterations = 5, time = 1)
@Fork(1)
@State(Scope.Benchmark)
public class RouteLookupBenchmark {

    @Param({"1", "200", "2000", "20000"})
    public int routes;

    private PathFirstRoutePredicateHandlerMapping mapping;
    private String hitPath;
    private String lastId;

    @Setup
    public void setup() {
        var paths =
                new PathRoutePredicateFactory(new org.springframework.boot.webflux.autoconfigure.WebFluxProperties());
        var methods = new MethodRoutePredicateFactory();
        List<Route> table = new ArrayList<>();
        for (int i = 0; i < routes; i++) {
            boolean templated = i % 2 == 1;
            String pattern = "/v1/svc" + (i / 20) + "/method" + (i % 20) + (templated ? "/{id}" : "");
            var pathPredicate = paths.apply(new PathRoutePredicateFactory.Config().setPatterns(List.of(pattern)));
            var methodConfig = new MethodRoutePredicateFactory.Config();
            methodConfig.setMethods(org.springframework.http.HttpMethod.GET);
            var methodPredicate = methods.apply(methodConfig);
            lastId = "r" + i;
            table.add(Route.async()
                    .id(lastId)
                    .uri("no://op")
                    .metadata(ScgRouteRegistrar.PATH_FIRST_METADATA, true)
                    .asyncPredicate(AsyncPredicate.from(pathPredicate).and(AsyncPredicate.from(methodPredicate)))
                    .build());
            hitPath = "/v1/svc" + (i / 20) + "/method" + (i % 20) + (templated ? "/42" : "");
        }
        RouteLocator locator = () -> Flux.fromIterable(table);
        mapping = new PathFirstRoutePredicateHandlerMapping(
                new FilteringWebHandler(List.of(), false), locator, new GlobalCorsProperties(), new MockEnvironment());
        if (!lookup(hitPath).equals(lastId)) throw new IllegalStateException("last route not resolved");
    }

    private String lookup(String path) {
        ServerWebExchange exchange = MockServerWebExchange.from(MockServerHttpRequest.get(path));
        Route r = mapping.lookupRoute(exchange).block();
        return r == null ? null : r.getId();
    }

    @Benchmark
    public String hit() {
        return lookup(hitPath);
    }

    @Benchmark
    public String miss() {
        return lookup("/nothing/here");
    }
}
