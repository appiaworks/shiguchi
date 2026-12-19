package dev.appiaworks.shiguchi.gateway;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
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
import org.springframework.http.server.PathContainer;
import org.springframework.web.reactive.accept.ApiVersionStrategy;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/**
 * SCG's route lookup, which tries the routes one by one, made cheaper for the routes
 * {@link ScgRouteRegistrar} writes: their path is tested first, and a route whose path cannot match
 * is dismissed without building its reactive predicate chain.
 *
 * <p>Every other route (configured, Java DSL, discovery) is evaluated exactly as SCG does it, and so
 * is a gateway route whose path does match. The order of the routes is SCG's.
 *
 * <p>The gateway's routes are also indexed by the literal leading segments of their path, so a
 * request only meets the routes that share its first segments, plus every route that is not the
 * gateway's. The table is read once and dropped when the routes refresh; until it exists the lookup
 * scans, as SCG does. Candidates are taken in table order, so the first match is the same one.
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

    /**
     * The route table in SCG's order and the index over it. {@code always} holds the routes with no
     * usable literal prefix; {@code byPrefix} maps {@code a/b} to the routes whose path starts with
     * the segments a and b. {@code maxDepth} is the longest prefix, so a request never builds more
     * keys than a route could have.
     */
    private record Table(Route[] routes, int[] always, Map<String, int[]> byPrefix, int maxDepth) {}

    private final AtomicReference<Table> table = new AtomicReference<>();

    /** Bumped by every refresh; a table read before one is not kept. */
    private final AtomicLong generation = new AtomicLong();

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
        generation.incrementAndGet();
        table.set(null);
        pathPredicates.clear();
    }

    // Follows RoutePredicateHandlerMapping.lookupRoute, apart from the path test.
    @Override
    protected Mono<Route> lookupRoute(ServerWebExchange exchange) {
        Table current = table.get();
        if (current == null) {
            long seen = generation.get();
            // The first request after a refresh scans as SCG does and builds the table on the way.
            return scan(exchange, routeLocator.getRoutes()).doOnSubscribe(s -> buildTable(seen));
        }
        return scan(exchange, Flux.fromArray(candidates(current, exchange)));
    }

    /** Whether the route table has been read and indexed. */
    boolean indexed() {
        return table.get() != null;
    }

    private void buildTable(long seen) {
        routeLocator.getRoutes().collectList().subscribe(routes -> {
            Table built = index(routes);
            // A refresh since the read means the table may already be out of date: leave it unset.
            if (generation.get() == seen) {
                table.set(built);
                if (generation.get() != seen) table.set(null);
            }
        });
    }

    private Mono<Route> scan(ServerWebExchange exchange, Flux<Route> routes) {
        return routes.filterWhen(route -> {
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

    private Table index(List<Route> routes) {
        Route[] all = routes.toArray(new Route[0]);
        List<Integer> always = new ArrayList<>();
        Map<String, List<Integer>> grouped = new HashMap<>();
        int maxDepth = 0;
        for (int i = 0; i < all.length; i++) {
            String prefix = literalPrefix(all[i]);
            if (prefix == null) {
                always.add(i);
                continue;
            }
            grouped.computeIfAbsent(prefix, k -> new ArrayList<>()).add(i);
            maxDepth = Math.max(maxDepth, depth(prefix));
        }
        Map<String, int[]> byPrefix = new HashMap<>();
        grouped.forEach(
                (k, v) -> byPrefix.put(k, v.stream().mapToInt(Integer::intValue).toArray()));
        return new Table(all, always.stream().mapToInt(Integer::intValue).toArray(), byPrefix, maxDepth);
    }

    private static int depth(String prefix) {
        int n = 0;
        for (int i = 0; i < prefix.length(); i++) if (prefix.charAt(i) == '/') n++;
        return n;
    }

    /**
     * The route's literal leading segments as {@code /a/b}, or null when it is not one of the
     * registrar's, has several patterns, or its first segment is not a plain literal. Stops at the
     * first segment holding a variable, a wildcard or anything that is matched other than by equality.
     */
    private String literalPrefix(Route route) {
        if (!route.getMetadata().containsKey(ScgRouteRegistrar.PATH_FIRST_METADATA)) return null;
        PathPredicate cached = pathPredicates.get(route.getId());
        if (cached == null || cached.route() != route) {
            cached = new PathPredicate(route, findPathPredicate(route));
            pathPredicates.put(route.getId(), cached);
        }
        if (cached.predicate() == null
                || !(cached.predicate().getConfig() instanceof PathRoutePredicateFactory.Config config)
                || config.getPatterns().size() != 1) {
            return null;
        }
        StringBuilder prefix = new StringBuilder();
        for (String segment : config.getPatterns().get(0).split("/")) {
            if (segment.isEmpty()) continue;
            if (!isLiteral(segment)) break;
            prefix.append('/').append(segment);
        }
        return prefix.isEmpty() ? null : prefix.toString();
    }

    private static boolean isLiteral(String segment) {
        for (int i = 0; i < segment.length(); i++) {
            char c = segment.charAt(i);
            if (c == '{' || c == '}' || c == '*' || c == '?' || c == '%' || c == ';' || c == '[') return false;
        }
        return true;
    }

    /** The routes that can match the request, in table order. */
    private static Route[] candidates(Table table, ServerWebExchange exchange) {
        int[] picked = table.always();
        if (table.byPrefix().isEmpty()) return pick(table.routes(), picked);
        StringBuilder key = new StringBuilder();
        int depth = 0;
        for (PathContainer.Element element :
                exchange.getRequest().getPath().pathWithinApplication().elements()) {
            if (!(element instanceof PathContainer.PathSegment segment)) continue;
            if (segment.valueToMatch().isEmpty()) continue;
            if (++depth > table.maxDepth()) break;
            key.append('/').append(segment.valueToMatch());
            int[] more = table.byPrefix().get(key.toString());
            if (more != null) {
                int[] merged = Arrays.copyOf(picked, picked.length + more.length);
                System.arraycopy(more, 0, merged, picked.length, more.length);
                picked = merged;
            }
        }
        if (picked != table.always()) Arrays.sort(picked);
        return pick(table.routes(), picked);
    }

    private static Route[] pick(Route[] routes, int[] indexes) {
        Route[] out = new Route[indexes.length];
        for (int i = 0; i < out.length; i++) out[i] = routes[indexes[i]];
        return out;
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
