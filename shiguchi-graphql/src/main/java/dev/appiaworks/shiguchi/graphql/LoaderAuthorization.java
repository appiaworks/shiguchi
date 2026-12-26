package dev.appiaworks.shiguchi.graphql;

import com.google.protobuf.Descriptors.Descriptor;
import com.google.protobuf.Descriptors.MethodDescriptor;
import dev.appiaworks.shiguchi.authz.AuthorizationRequest;
import dev.appiaworks.shiguchi.config.RestBatchLoaderConfig;
import dev.appiaworks.shiguchi.gateway.GatewayAuthorizationEnforcer;
import dev.appiaworks.shiguchi.rest.QueryParameterValidator;
import dev.appiaworks.shiguchi.routing.GrpcRouteRegistry;
import dev.appiaworks.shiguchi.routing.RouteDefinition;
import dev.appiaworks.shiguchi.routing.ServiceEndpointContext;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Stream;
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
 * checked.
 *
 * <p>A route with no scopes and no rules is checked only when something other than the default
 * authorizer decides ({@link GatewayAuthorizationEnforcer#decidesPerCaller()}): a custom
 * {@code GatewayAuthorizer} or a {@code GatewayPolicy} bean, throttling ones included. With neither,
 * an open schema pays nothing.
 *
 * <p>The check sees the request as the backend gets it. A loader that sends the whole batch in one
 * list field (every gRPC loader, a REST batch endpoint) is checked once per batch, the list under
 * that field's proto and JSON names and under {@code keys}. A REST loader that calls once per id,
 * and any loader whose route has {@code authz} rules, is checked once per key (the rule's
 * {@code id_field} is then the key). A denial fails only the keys it covers. It runs only for a load
 * made on behalf of a GraphQL request, marked by {@link GraphQlRequestContext#withCaller}; a
 * headless load (an enrichment run by a Kafka or lambda host) has no caller and runs as the host.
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
     * when all are allowed, when the load has no caller, or when there is nothing to check.
     */
    Mono<Map<String, Throwable>> denied(String name, List<String> keys) {
        return Mono.deferContextual(ctx -> {
            Map<String, List<String>> headers = callerHeaders(ctx);
            if (headers == null || keys.isEmpty()) return Mono.just(Map.<String, Throwable>of());
            GatewayAuthorizationEnforcer gate = enforcer.getIfAvailable();
            if (gate == null) return Mono.just(Map.<String, Throwable>of());
            Loader loader = loader(name);
            List<RouteDefinition> routes = loader.routes();
            // a custom authorizer or a policy decides on routes with no scopes or rules too
            if (!gate.decidesPerCaller()) {
                routes =
                        routes.stream().filter(LoaderAuthorization::isProtected).toList();
            }
            if (routes.isEmpty()) return Mono.just(Map.<String, Throwable>of());
            return check(gate, loader, routes, keys, headers);
        });
    }

    /** True while any loader's route has scopes or rules: a nested load may then differ per caller. */
    boolean protectsLoads() {
        // published snapshots only: this runs on the request path, while a schema reload may rescan
        if (grpc != null && grpc.loaderRoutes().stream().anyMatch(LoaderAuthorization::isProtected)) return true;
        if (rest == null) return false;
        return Stream.concat(rest.getLoaders().keySet().stream(), rest.getGroupedLoaders().keySet().stream())
                .anyMatch(n -> loader(n).routes().stream().anyMatch(LoaderAuthorization::isProtected));
    }

    @SuppressWarnings("unchecked")
    private static Map<String, List<String>> callerHeaders(ContextView ctx) {
        return (Map<String, List<String>>) ctx.getOrDefault(CALLER_HEADERS, null);
    }

    private Mono<Map<String, Throwable>> check(
            GatewayAuthorizationEnforcer gate,
            Loader loader,
            List<RouteDefinition> routes,
            List<String> keys,
            Map<String, List<String>> headers) {
        boolean perKey = loader.perKey()
                || routes.stream().anyMatch(r -> !r.getAuthzRules().isEmpty());
        if (!perKey) {
            return Flux.fromIterable(routes)
                    .concatMap(route -> run(gate, route, batchArguments(loader, route, keys), headers))
                    .next()
                    .map(e -> allFailed(keys, e))
                    .defaultIfEmpty(Map.of());
        }
        return Flux.fromIterable(keys)
                .flatMap(
                        key -> Flux.fromIterable(routes)
                                .concatMap(route -> run(gate, route, keyArguments(loader, route, key), headers))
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
     * The arguments of a batch check: the keys as {@code keys} and, under every spelling of the
     * field the backend receives them in, as that field.
     */
    private Map<String, Object> batchArguments(Loader loader, RouteDefinition route, List<String> keys) {
        Map<String, Object> args = new LinkedHashMap<>();
        args.put("keys", keys);
        put(args, route, loader.idsField(route), keys);
        return args;
    }

    /**
     * The arguments a per-key check sees: the key under {@code id}, {@code key}, the field the backend
     * receives ids in and every variable of the route's HTTP path and of the loader's endpoint, so a
     * rule's {@code id_field} and an authorizer find it.
     */
    private Map<String, Object> keyArguments(Loader loader, RouteDefinition route, String key) {
        Map<String, Object> args = new LinkedHashMap<>();
        args.put("id", key);
        args.put("key", key);
        put(args, route, route.getLoaderIdsField(), key);
        put(args, route, loader.idsField(route), key);
        for (String variable : pathVariables(route.getHttpPath())) put(args, route, variable, key);
        for (String name : loader.idQueryParameters()) put(args, route, name, key);
        return args;
    }

    /** Puts {@code value} under {@code name} and the other spellings the backend accepts for it. */
    private void put(Map<String, Object> args, RouteDefinition route, String name, Object value) {
        if (name == null || name.isBlank()) return;
        args.put(name, value);
        args.put(GrpcBatchDataLoaderRegistrar.snakeToCamel(name), value);
        Descriptor input = inputType(route);
        if (input == null) return;
        for (String spelling : QueryParameterValidator.spellings(input, name)) args.put(spelling, value);
    }

    private Descriptor inputType(RouteDefinition route) {
        GrpcRouteRegistry routes = registry.getIfAvailable();
        ServiceEndpointContext ctx = routes == null ? null : routes.contextFor(route);
        if (ctx == null) return null;
        return ctx.lookupMethod(route.getFullServiceName(), route.getMethodName())
                .map(MethodDescriptor::getInputType)
                .orElse(null);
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

    private static boolean isProtected(RouteDefinition route) {
        return !route.getAuthScopes().isEmpty() || !route.getAuthzRules().isEmpty();
    }

    /**
     * A loader's routes and the shape of its backend requests. {@code rest} is null for a gRPC loader,
     * which always sends the whole batch in the route's loader ids field.
     */
    private record Loader(List<RouteDefinition> routes, RestBatchLoaderConfig rest) {

        /** Whether the backend is called once per key. */
        boolean perKey() {
            return rest != null && !rest.isBatchEndpoint();
        }

        /** The request field that carries the list of ids, or null when the ids go one per call. */
        String idsField(RouteDefinition route) {
            if (rest == null) return route.getLoaderIdsField();
            return rest.isBatchEndpoint() ? rest.getIdsParam() : null;
        }

        /** The query parameters a per-key endpoint puts the id in ({@code ?bookId={id}}). */
        List<String> idQueryParameters() {
            String endpoint = rest == null ? null : rest.getEndpoint();
            int query = endpoint == null ? -1 : endpoint.indexOf('?');
            if (!perKey() || query < 0) return List.of();
            return Arrays.stream(endpoint.substring(query + 1).split("&"))
                    .filter(p -> p.endsWith("={id}"))
                    .map(p -> p.substring(0, p.indexOf('=')))
                    .toList();
        }
    }

    private Loader loader(String name) {
        RouteDefinition viaGrpc = grpc == null ? null : grpc.routeOf(name);
        if (viaGrpc != null) return new Loader(List.of(viaGrpc), null);
        String[] source = rest == null ? null : rest.sourceOf(name);
        if (source == null) return new Loader(List.of(), null);
        return new Loader(restRoutes(source[0], source[1]), rest.configOf(name));
    }

    private List<RouteDefinition> restRoutes(String service, String endpoint) {
        GrpcRouteRegistry routes = registry.getIfAvailable();
        if (routes == null || endpoint == null) return List.of();
        String[] want = segments(endpoint);
        Set<RouteDefinition> out = new LinkedHashSet<>();
        Set<RouteDefinition> aligned = new LinkedHashSet<>();
        for (ServiceEndpointContext ctx : routes.contextsInStableOrder()) {
            if (!ctx.isRestDownstream() || !service.equals(ctx.getConfig().getName())) continue;
            for (RouteDefinition route : ctx.getRoutes()) {
                if (route.getHttpPath() == null || !"GET".equalsIgnoreCase(route.getHttpMethod())) continue;
                String[] have = segments(route.getHttpPath());
                if (!matches(want, have)) continue;
                out.add(route);
                if (lineUp(want, have)) aligned.add(route);
            }
        }
        if (out.isEmpty()) log.debug("No route describes the REST loader endpoint {} of {}", endpoint, service);
        // A variable matches any segment, so /books/{id} also matches /books/search. A protected match
        // is always checked; an open one only when it lines up, unless none does.
        if (!aligned.isEmpty()) out.removeIf(r -> !isProtected(r) && !aligned.contains(r));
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

    /** Whether two matching paths have their variables in the same places. */
    private static boolean lineUp(String[] a, String[] b) {
        for (int i = 0; i < a.length; i++) {
            if (a[i].startsWith("{") != b[i].startsWith("{")) return false;
        }
        return true;
    }
}
