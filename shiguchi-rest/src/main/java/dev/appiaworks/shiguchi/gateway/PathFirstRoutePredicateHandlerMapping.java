package dev.appiaworks.shiguchi.gateway;

import java.util.concurrent.ConcurrentHashMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.cloud.gateway.config.GlobalCorsProperties;
import org.springframework.cloud.gateway.event.RefreshRoutesResultEvent;
import org.springframework.cloud.gateway.handler.FilteringWebHandler;
import org.springframework.cloud.gateway.handler.RoutePredicateHandlerMapping;
import org.springframework.cloud.gateway.handler.predicate.GatewayPredicate;
import org.springframework.cloud.gateway.handler.predicate.PathRoutePredicateFactory;
import org.springframework.cloud.gateway.route.Route;
import org.springframework.cloud.gateway.route.RouteLocator;
import org.springframework.cloud.gateway.support.ServerWebExchangeUtils;
import org.springframework.context.ApplicationListener;
import org.springframework.core.env.Environment;
import org.springframework.web.reactive.accept.ApiVersionStrategy;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;

/**
 * SCG's route lookup, which tries the routes one by one, made cheaper for the routes
 * {@link ScgRouteRegistrar} writes: their path is tested first, and a route whose path cannot match
 * is dismissed without building its reactive predicate chain.
 *
 * <p>Every other route (configured, Java DSL, discovery) is evaluated exactly as SCG does it, and so
 * is a gateway route whose path does match. The order of the routes is SCG's.
 */
class PathFirstRoutePredicateHandlerMapping extends RoutePredicateHandlerMapping
        implements ApplicationListener<RefreshRoutesResultEvent> {

    // SCG's logger name, so that its usual log settings keep applying to these messages.
    private static final Logger log = LoggerFactory.getLogger(RoutePredicateHandlerMapping.class);

    private static final Mono<Boolean> NO_MATCH = Mono.just(false);

    private final RouteLocator routeLocator;

    /** By route id; an entry is only good for the very {@link Route} instance it was read from. */
    private final ConcurrentHashMap<String, PathPredicate> pathPredicates = new ConcurrentHashMap<>();

    private record PathPredicate(Route route, GatewayPredicate predicate) {}

    PathFirstRoutePredicateHandlerMapping(
            FilteringWebHandler webHandler,
            RouteLocator routeLocator,
            GlobalCorsProperties globalCorsProperties,
            Environment environment) {
        super(webHandler, routeLocator, globalCorsProperties, environment);
        this.routeLocator = routeLocator;
    }

    /** Takes what {@code GatewayAutoConfiguration.routePredicateHandlerMapping} takes. */
    static PathFirstRoutePredicateHandlerMapping create(
            FilteringWebHandler webHandler,
            RouteLocator routeLocator,
            GlobalCorsProperties globalCorsProperties,
            Environment environment,
            ObjectProvider<ApiVersionStrategy> apiVersionStrategy) {
        var mapping =
                new PathFirstRoutePredicateHandlerMapping(webHandler, routeLocator, globalCorsProperties, environment);
        apiVersionStrategy.ifAvailable(mapping::setApiVersionStrategy);
        return mapping;
    }

    @Override
    public void onApplicationEvent(RefreshRoutesResultEvent event) {
        pathPredicates.clear();
    }

    // Follows RoutePredicateHandlerMapping.lookupRoute, apart from the path test.
    @Override
    protected Mono<Route> lookupRoute(ServerWebExchange exchange) {
        return routeLocator
                .getRoutes()
                .filterWhen(route -> {
                    exchange.getAttributes().put(ServerWebExchangeUtils.GATEWAY_PREDICATE_ROUTE_ATTR, route.getId());
                    try {
                        if (pathRulesOut(route, exchange)) return NO_MATCH;
                        return route.getPredicate().apply(exchange);
                    } catch (Exception e) {
                        log.error("Error applying predicate for route: {}", route.getId(), e);
                    }
                    return NO_MATCH;
                })
                .next()
                .map(route -> {
                    log.debug("Route matched: {}", route.getId());
                    validateRoute(route, exchange);
                    return route;
                });
    }

    /**
     * Whether the route is one of the registrar's and its path predicate rejects the request. A path
     * predicate leaves nothing on the exchange when it rejects, and asking it again after it accepts,
     * as the whole chain then does, writes the same values.
     */
    boolean pathRulesOut(Route route, ServerWebExchange exchange) {
        if (!route.getMetadata().containsKey(ScgRouteRegistrar.PATH_FIRST_METADATA)) return false;
        PathPredicate cached = pathPredicates.get(route.getId());
        if (cached == null || cached.route() != route) {
            cached = new PathPredicate(route, findPathPredicate(route));
            pathPredicates.put(route.getId(), cached);
        }
        return cached.predicate() != null && !cached.predicate().test(exchange);
    }

    private static GatewayPredicate findPathPredicate(Route route) {
        GatewayPredicate[] found = new GatewayPredicate[1];
        route.getPredicate().accept(predicate -> {
            if (predicate instanceof GatewayPredicate leaf
                    && leaf.getConfig() instanceof PathRoutePredicateFactory.Config) {
                found[0] = leaf;
            }
        });
        return found[0];
    }
}
