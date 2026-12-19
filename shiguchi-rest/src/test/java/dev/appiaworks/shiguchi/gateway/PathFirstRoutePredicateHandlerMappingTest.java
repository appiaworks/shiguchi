package dev.appiaworks.shiguchi.gateway;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.boot.webflux.autoconfigure.WebFluxProperties;
import org.springframework.cloud.gateway.config.GlobalCorsProperties;
import org.springframework.cloud.gateway.handler.AsyncPredicate;
import org.springframework.cloud.gateway.handler.FilteringWebHandler;
import org.springframework.cloud.gateway.handler.RoutePredicateHandlerMapping;
import org.springframework.cloud.gateway.handler.predicate.GatewayPredicate;
import org.springframework.cloud.gateway.handler.predicate.PathRoutePredicateFactory;
import org.springframework.cloud.gateway.route.Route;
import org.springframework.cloud.gateway.route.RouteLocator;
import org.springframework.cloud.gateway.support.ServerWebExchangeUtils;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Flux;

@DisplayName("PathFirstRoutePredicateHandlerMapping")
class PathFirstRoutePredicateHandlerMappingTest {

    private final AtomicInteger afterPath = new AtomicInteger();
    private final List<Route> table = new ArrayList<>();
    private final RouteLocator locator = () -> Flux.fromIterable(table);
    private final PathFirstRoutePredicateHandlerMapping mapping = new PathFirstRoutePredicateHandlerMapping(
            mock(FilteringWebHandler.class), locator, new GlobalCorsProperties(), new MockEnvironment());

    private static GatewayPredicate path(String pattern) {
        var config = new PathRoutePredicateFactory.Config().setPatterns(List.of(pattern));
        return (GatewayPredicate) new PathRoutePredicateFactory(new WebFluxProperties()).apply(config);
    }

    /** The given path predicate AND one that counts how often the chain got past the path. */
    private Route route(String id, GatewayPredicate path, boolean marked) {
        var route = Route.async()
                .id(id)
                .uri("no://op")
                .asyncPredicate(AsyncPredicate.from(path).and(AsyncPredicate.from(e -> {
                    afterPath.incrementAndGet();
                    return true;
                })));
        if (marked) route.metadata(ScgRouteRegistrar.PATH_FIRST_METADATA, true);
        return route.build();
    }

    private void refresh() {
        mapping.onApplicationEvent(new org.springframework.cloud.gateway.event.RefreshRoutesResultEvent(this));
    }

    private static ServerWebExchange exchange(String path) {
        return MockServerWebExchange.from(MockServerHttpRequest.get(path));
    }

    @Test
    @DisplayName("GIVEN a gateway route WHEN its path does not match SHOULD rule it out and leave no attributes")
    void given_markedRoute_when_pathDiffers_should_ruleItOut() {
        var exchange = exchange("/b/1");

        assertThat(mapping.pathRulesOut(route("a", path("/a/{x}"), true), exchange))
                .isTrue();
        assertThat(ServerWebExchangeUtils.getUriTemplateVariables(exchange)).isEmpty();
        assertThat(afterPath).hasValue(0);
    }

    @Test
    @DisplayName("GIVEN a gateway route WHEN its path matches SHOULD run the whole chain and keep the variables")
    void given_markedRoute_when_pathMatches_should_runTheChain() {
        table.add(route("a", path("/a/{x}"), true));
        table.add(route("b", path("/b/{y}"), true));
        var exchange = exchange("/b/1");

        assertThat(mapping.lookupRoute(exchange).block().getId()).isEqualTo("b");
        assertThat(ServerWebExchangeUtils.getUriTemplateVariables(exchange))
                .containsOnly(java.util.Map.entry("y", "1"));
        assertThat(afterPath).hasValue(1);
    }

    @Test
    @DisplayName("GIVEN a route the gateway did not write WHEN its path does not match SHOULD leave it to SCG")
    void given_unmarkedOrRoute_when_pathDiffers_should_evaluateTheChain() {
        var either = Route.async()
                .id("either")
                .uri("no://op")
                .asyncPredicate(AsyncPredicate.from(path("/a")).or(AsyncPredicate.from(e -> true)))
                .build();
        table.add(either);

        assertThat(mapping.lookupRoute(exchange("/b")).block()).isSameAs(either);
    }

    @Test
    @DisplayName("GIVEN a route replaced under the same id WHEN looked up SHOULD use the new path")
    void given_replacedRoute_when_lookedUp_should_useTheNewPath() {
        table.add(route("a", path("/a"), true));
        assertThat(mapping.lookupRoute(exchange("/b")).block()).isNull();
        mapping.lookupRoute(exchange("/b")).block();

        table.set(0, route("a", path("/b"), true));
        refresh();

        assertThat(mapping.lookupRoute(exchange("/b")).block()).isSameAs(table.get(0));
    }

    @Test
    @DisplayName("GIVEN indexed and other routes WHEN looked up SHOULD pick what a scan picks, in table order")
    void given_mixedTable_when_lookedUp_should_matchTheScan() {
        table.add(route("static", path("/v1/svc1/list"), true));
        table.add(route("other", path("/v1/svc2/**"), false));
        table.add(route("templ", path("/v1/svc1/{id}"), true));
        table.add(route("deep", path("/v1/svc1/{id}/items/{item}"), true));
        table.add(route("var-first", path("/{tenant}/ping"), true));
        table.add(route("encoded", path("/v1/caf%C3%A9"), true));
        table.add(route("root", path("/"), true));
        table.add(route("late", path("/zzz/{x}"), true));
        var paths = List.of(
                "/v1/svc1/list",
                "/v1/svc1/list/",
                "/v1/svc1/9",
                "/v1/svc1/9/items/3",
                "/v1/svc2/9",
                "/acme/ping",
                "/v1/caf%C3%A9",
                "/v1/%73vc1/list",
                "/",
                "/zzz/1",
                "/zzz",
                "/nothing",
                "//v1//svc1//list");

        var scanned = new ArrayList<String>();
        for (String p : paths) {
            var route = mapping.lookupRoute(exchange(p)).block();
            scanned.add(route == null ? null : route.getId());
        }
        refresh();
        mapping.lookupRoute(exchange("/warm")).block();
        mapping.lookupRoute(exchange("/warm")).block();
        assertThat(mapping.indexed()).isTrue();
        var indexed = new ArrayList<String>();
        for (String p : paths) {
            var route = mapping.lookupRoute(exchange(p)).block();
            indexed.add(route == null ? null : route.getId());
        }

        assertThat(indexed).isEqualTo(scanned);
        assertThat(scanned).contains("static", "other", "templ", "deep", "var-first", "late");
    }

    @Test
    @DisplayName("GIVEN a refresh WHEN the routes changed SHOULD forget the table")
    void given_refresh_when_routesChanged_should_forgetTheTable() {
        table.add(route("a", path("/a/{x}"), true));
        mapping.lookupRoute(exchange("/a/1")).block();
        mapping.lookupRoute(exchange("/a/1")).block();
        assertThat(mapping.indexed()).isTrue();

        refresh();

        assertThat(mapping.indexed()).isFalse();
    }

    @Test
    @DisplayName("GIVEN an application with its own handler mapping WHEN configured SHOULD keep it")
    void given_ownHandlerMapping_when_configured_should_keepIt() {
        new ApplicationContextRunner()
                .withUserConfiguration(OwnMapping.class, PathFirstRouteLookupConfiguration.class)
                .run(context -> {
                    assertThat(context).hasSingleBean(RoutePredicateHandlerMapping.class);
                    assertThat(context.getBean(RoutePredicateHandlerMapping.class))
                            .isNotInstanceOf(PathFirstRoutePredicateHandlerMapping.class);
                });
    }

    @Test
    @DisplayName("GIVEN no SCG auto-configuration WHEN configured SHOULD add no handler mapping")
    void given_noScg_when_configured_should_addNothing() {
        new ApplicationContextRunner()
                .withUserConfiguration(PathFirstRouteLookupConfiguration.class)
                .run(context -> assertThat(context).hasNotFailed().doesNotHaveBean(RoutePredicateHandlerMapping.class));
    }

    @Configuration(proxyBeanMethods = false)
    static class OwnMapping {
        @Bean
        RoutePredicateHandlerMapping routePredicateHandlerMapping() {
            return new RoutePredicateHandlerMapping(
                    mock(FilteringWebHandler.class), Flux::empty, new GlobalCorsProperties(), new MockEnvironment());
        }
    }
}
