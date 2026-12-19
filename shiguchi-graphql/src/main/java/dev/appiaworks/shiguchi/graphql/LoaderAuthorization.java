package dev.appiaworks.shiguchi.graphql;

import dev.appiaworks.shiguchi.authz.AuthorizationRequest;
import dev.appiaworks.shiguchi.gateway.GatewayAuthorizationEnforcer;
import dev.appiaworks.shiguchi.routing.GrpcRouteRegistry;
import dev.appiaworks.shiguchi.routing.RouteDefinition;
import dev.appiaworks.shiguchi.routing.ServiceEndpointContext;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.util.context.ContextView;

/**
 * Authorizes a nested load (a relationship, an {@code _entities} representation) against the route
 * that serves it, for the caller of the GraphQL request.
 *
 * <p>A relationship does not go through the route's own data fetcher: the {@code DataLoader} calls the
 * backend directly. Without this check a caller who may not call a scoped route (or lacks the
 * relation an {@code authz} rule asks for) could still read its data as a child of another field.
 *
 * <p>The loader name (a type, or {@code Type#by:field}) is resolved to its route: a gRPC loader to the
 * route it was scanned from, a REST loader to the GET route of its service whose path matches the
 * loader's endpoint. A bean loader, or a REST endpoint no route describes, has no route and is not
 * checked. A route with no scopes and no rules is a no-op, so an open schema pays nothing.
 *
 * <p>The check runs per batch, for the keys of the batch: without {@code authz} rules once for the
 * whole batch, with rules once per key (the rule's {@code id_field} is then the key). A denial fails
 * only the keys it covers. It runs only for a load made on behalf of a GraphQL request, marked by
 * {@link GraphQlRequestContext#withCaller}; a headless load (an enrichment run by a Kafka or lambda
 * host) has no caller and runs as the host.
 */
@Component
final class LoaderAuthorization {

    private static final Logger log = LoggerFactory.getLogger(LoaderAuthorization.class);

    /** Reactor context key under which a request's headers mark a load as made for a caller. */
    static final Object CALLER_HEADERS = new Object();

    private static final int KEY_CONCURRENCY = 16;

    private final ObjectProvider<GatewayAuthorizationEnforcer> enforcer;
    private final GrpcBatchDataLoaderRegistrar grpc;
    private final RestBatchDataLoaderRegistrar rest;
    private final ObjectProvider<GrpcRouteRegistry> registry;

    @Autowired
    LoaderAuthorization(
            ObjectProvider<GatewayAuthorizationEnforcer> enforcer,
            Optional<GrpcBatchDataLoaderRegistrar> grpc,
            Optional<RestBatchDataLoaderRegistrar> rest,
            ObjectProvider<GrpcRouteRegistry> registry) {
        this(enforcer, grpc.orElse(null), rest.orElse(null), registry);
    }

    LoaderAuthorization(
            ObjectProvider<GatewayAuthorizationEnforcer> enforcer,
            GrpcBatchDataLoaderRegistrar grpc,
            RestBatchDataLoaderRegistrar rest,
            ObjectProvider<GrpcRouteRegistry> registry) {
        this.enforcer = enforcer;
        this.grpc = grpc;
        this.rest = rest;
        this.registry = registry;
    }

    /**
     * The keys of {@code keys} the caller may not load from loader {@code name}, with why; empty
     * when all are allowed, when the load has no caller, or when the loader has no protected route.
     */
    Mono<Map<String, Throwable>> denied(String name, List<String> keys) {
        return Mono.deferContextual(ctx -> {
            Map<String, List<String>> headers = callerHeaders(ctx);
            if (headers == null || keys.isEmpty()) return Mono.just(Map.<String, Throwable>of());
            List<RouteDefinition> routes = protectedRoutes(name);
            if (routes.isEmpty()) return Mono.just(Map.<String, Throwable>of());
            GatewayAuthorizationEnforcer gate = enforcer.getIfAvailable();
            if (gate == null) return Mono.just(Map.<String, Throwable>of());
            return check(gate, routes, keys, headers);
        });
    }

    @SuppressWarnings("unchecked")
    private static Map<String, List<String>> callerHeaders(ContextView ctx) {
        return (Map<String, List<String>>) ctx.getOrDefault(CALLER_HEADERS, null);
    }

    private Mono<Map<String, Throwable>> check(
            GatewayAuthorizationEnforcer gate,
            List<RouteDefinition> routes,
            List<String> keys,
            Map<String, List<String>> headers) {
        boolean perKey = routes.stream().anyMatch(r -> !r.getAuthzRules().isEmpty());
        if (!perKey) {
            Map<String, Object> args = Map.of("keys", keys);
            return Flux.fromIterable(routes)
                    .concatMap(route -> run(gate, route, args, headers))
                    .next()
                    .map(e -> allFailed(keys, e))
                    .defaultIfEmpty(Map.of());
        }
        return Flux.fromIterable(keys)
                .flatMap(
                        key -> Flux.fromIterable(routes)
                                .concatMap(route -> run(gate, route, keyArguments(route, key), headers))
                                .next()
                                .map(e -> Map.entry(key, e)),
                        KEY_CONCURRENCY)
                .collectMap(Map.Entry::getKey, Map.Entry::getValue, LinkedHashMap::new);
    }

    /** The error {@code route} denies with, or nothing when it allows. */
    private static Mono<Throwable> run(
            GatewayAuthorizationEnforcer gate,
            RouteDefinition route,
            Map<String, Object> args,
            Map<String, List<String>> headers) {
        return gate.enforce(route, args, null, headers, AuthorizationRequest.Surface.GRAPHQL)
                .then(Mono.<Throwable>empty())
                .onErrorResume(e -> Mono.just(e));
    }

    private static Map<String, Throwable> allFailed(List<String> keys, Throwable cause) {
        Map<String, Throwable> out = new LinkedHashMap<>();
        for (String key : keys) out.put(key, cause);
        return out;
    }

    /**
     * The arguments a per-key check sees: the key under {@code id}, {@code key}, the route's loader
     * ids field and every path variable of its HTTP path, so a rule's {@code id_field} finds it.
     */
    private static Map<String, Object> keyArguments(RouteDefinition route, String key) {
        Map<String, Object> args = new LinkedHashMap<>();
        args.put("id", key);
        args.put("key", key);
        String idsField = route.getLoaderIdsField();
        if (idsField != null && !idsField.isBlank()) args.put(idsField, key);
        for (String variable : pathVariables(route.getHttpPath())) args.put(variable, key);
        return args;
    }

    private static List<String> pathVariables(String path) {
        List<String> out = new ArrayList<>();
        if (path == null) return out;
        for (String segment : path.split("/")) {
            if (segment.length() > 2 && segment.startsWith("{") && segment.endsWith("}")) {
                out.add(segment.substring(1, segment.length() - 1));
            }
        }
        return out;
    }

    /** The routes behind loader {@code name} that have scopes or rules. */
    private List<RouteDefinition> protectedRoutes(String name) {
        List<RouteDefinition> found = new ArrayList<>();
        RouteDefinition viaGrpc = grpc == null ? null : grpc.routeOf(name);
        if (viaGrpc != null) {
            found.add(viaGrpc);
        } else if (rest != null) {
            String[] source = rest.sourceOf(name);
            if (source != null) found.addAll(restRoutes(source[0], source[1]));
        }
        found.removeIf(r -> r.getAuthScopes().isEmpty() && r.getAuthzRules().isEmpty());
        return found;
    }

    private List<RouteDefinition> restRoutes(String service, String endpoint) {
        GrpcRouteRegistry routes = registry.getIfAvailable();
        if (routes == null || endpoint == null) return List.of();
        String[] want = segments(endpoint);
        Set<RouteDefinition> out = new LinkedHashSet<>();
        for (ServiceEndpointContext ctx : routes.contextsInStableOrder()) {
            if (!ctx.isRestDownstream() || !service.equals(ctx.getConfig().getName())) continue;
            for (RouteDefinition route : ctx.getRoutes()) {
                if (route.getHttpPath() != null
                        && "GET".equalsIgnoreCase(route.getHttpMethod())
                        && matches(want, segments(route.getHttpPath()))) {
                    out.add(route);
                }
            }
        }
        if (out.isEmpty()) log.debug("No route describes the REST loader endpoint {} of {}", endpoint, service);
        return new ArrayList<>(out);
    }

    private static String[] segments(String path) {
        int query = path.indexOf('?');
        String bare = query < 0 ? path : path.substring(0, query);
        return bare.replaceAll("^/+|/+$", "").split("/");
    }

    private static boolean matches(String[] a, String[] b) {
        if (a.length != b.length) return false;
        for (int i = 0; i < a.length; i++) {
            if (a[i].startsWith("{") || b[i].startsWith("{")) continue;
            if (!a[i].equals(b[i])) return false;
        }
        return true;
    }
}
