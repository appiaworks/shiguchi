package dev.appiaworks.shiguchi.graphql;

import dev.appiaworks.shiguchi.gateway.GrpcMetadataPopulator;
import dev.appiaworks.shiguchi.routing.RouteDefinition;
import graphql.GraphQLContext;
import io.grpc.Metadata;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.util.LinkedCaseInsensitiveMap;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;

/**
 * Builds the outbound gRPC metadata for a GraphQL operation the way the REST surface does:
 * {@link GrpcMetadataPopulator#build} over the inbound request, run inside the request's Reactor
 * context so the caller's principal, credential and forwarded headers are the ones sent. An
 * operation run in-process has no request: {@link GrpcMetadataPopulator#buildWithoutRequest} over
 * the values the caller put under the {@link GraphQlCallerContext} keys.
 */
final class GraphQlMetadata {

    private static final Logger log = LoggerFactory.getLogger(GraphQlMetadata.class);

    private static final Metadata.Key<String> PRINCIPAL_KEY =
            Metadata.Key.of("x-principal", Metadata.ASCII_STRING_MARSHALLER);
    private static final Metadata.Key<String> AUTHORIZATION_KEY =
            Metadata.Key.of("authorization", Metadata.ASCII_STRING_MARSHALLER);

    private GraphQlMetadata() {}

    /**
     * The metadata for a call made for {@code graphQlContext}'s operation. Without an exchange
     * only the principal can be sent. Without a populator (a loader built by hand) only the
     * inbound Authorization header is copied.
     */
    static Mono<Metadata> build(GraphQLContext graphQlContext, GrpcMetadataPopulator populator) {
        return build(graphQlContext, populator, null);
    }

    /** As above, naming the route so a per-backend credential source can choose; {@code null} when unknown. */
    static Mono<Metadata> build(GraphQLContext graphQlContext, GrpcMetadataPopulator populator, RouteDefinition route) {
        if (GraphQlRequestContext.inProcess(graphQlContext)) {
            Metadata callerMetadata = callerMetadata(graphQlContext);
            Map<String, List<String>> callerHeaders = callerHeaders(graphQlContext);
            if (populator == null) {
                return Mono.just(authorizationOnly(callerMetadata, callerHeaders));
            }
            return GraphQlRequestContext.within(
                    graphQlContext, populator.buildWithoutRequest(callerMetadata, callerHeaders, route));
        }
        ServerWebExchange exchange = exchange(graphQlContext);
        if (populator == null) {
            return Mono.just(authorizationOnly(exchange));
        }
        Mono<Metadata> metadata = exchange != null
                ? populator.build(exchange.getRequest(), route)
                : ReactiveSecurityContextHolder.getContext()
                        .map(SecurityContext::getAuthentication)
                        .map(auth -> auth != null ? auth.getName() : "anonymous")
                        .defaultIfEmpty("anonymous")
                        .map(principal -> {
                            Metadata md = new Metadata();
                            md.put(PRINCIPAL_KEY, principal);
                            return md;
                        });
        return GraphQlRequestContext.within(
                graphQlContext, metadata.map(md -> withSocketToken(graphQlContext, populator, md)));
    }

    /**
     * An operation on a WebSocket authenticated by its {@code connection_init} bearer has no
     * Authorization header to copy: sends that validated token, unless a credential source owns the
     * upstream credential.
     */
    private static Metadata withSocketToken(
            GraphQLContext graphQlContext, GrpcMetadataPopulator populator, Metadata md) {
        if (populator.hasCredentialSource() || md.containsKey(AUTHORIZATION_KEY)) return md;
        if (graphQlContext != null
                && graphQlContext.get(GraphQlCallerContext.SOCKET_TOKEN) instanceof String token
                && !token.isBlank()) {
            md.put(AUTHORIZATION_KEY, "Bearer " + token);
        }
        return md;
    }

    /**
     * The inbound request headers of {@code graphQlContext}'s operation. Without an exchange (an
     * in-process operation), the headers the caller put under {@link GraphQlCallerContext#HEADERS};
     * empty when there are none.
     */
    static Map<String, List<String>> requestHeaders(GraphQLContext graphQlContext) {
        ServerWebExchange exchange = GraphQlRequestContext.inProcess(graphQlContext) ? null : exchange(graphQlContext);
        return exchange == null
                ? callerHeaders(graphQlContext)
                : exchange.getRequest().getHeaders().asMultiValueMap();
    }

    private static Metadata callerMetadata(GraphQLContext graphQlContext) {
        Object value = GraphQlRequestContext.get(graphQlContext, GraphQlCallerContext.METADATA);
        if (value == null || value instanceof Metadata) return (Metadata) value;
        log.warn(
                "Ignoring {}: expected io.grpc.Metadata, found {}",
                GraphQlCallerContext.METADATA,
                value.getClass().getName());
        return null;
    }

    /** The caller's headers as a case-insensitive map; String values count as one-element lists. */
    private static Map<String, List<String>> callerHeaders(GraphQLContext graphQlContext) {
        Object value = GraphQlRequestContext.get(graphQlContext, GraphQlCallerContext.HEADERS);
        if (value == null) return Map.of();
        if (!(value instanceof Map<?, ?> map)) {
            log.warn(
                    "Ignoring {}: expected a Map<String, List<String>>, found {}",
                    GraphQlCallerContext.HEADERS,
                    value.getClass().getName());
            return Map.of();
        }
        Map<String, List<String>> headers = new LinkedCaseInsensitiveMap<>();
        map.forEach((name, values) -> {
            if (!(name instanceof String key)) return;
            List<String> strings = new ArrayList<>();
            if (values instanceof Iterable<?> iterable) {
                iterable.forEach(v -> {
                    if (v != null) strings.add(v.toString());
                });
            } else if (values != null) {
                strings.add(values.toString());
            }
            if (!strings.isEmpty()) headers.put(key, List.copyOf(strings));
        });
        return headers;
    }

    private static ServerWebExchange exchange(GraphQLContext graphQlContext) {
        try {
            return graphQlContext == null ? null : graphQlContext.get(ServerWebExchange.class);
        } catch (Exception e) {
            log.debug("Could not read the exchange from the GraphQL context: {}", e.getMessage());
            return null;
        }
    }

    private static Metadata authorizationOnly(ServerWebExchange exchange) {
        Metadata metadata = new Metadata();
        if (exchange != null) {
            String auth = exchange.getRequest().getHeaders().getFirst("Authorization");
            if (auth != null && !auth.isBlank()) {
                metadata.put(AUTHORIZATION_KEY, auth);
            }
        }
        return metadata;
    }

    /** As {@link #authorizationOnly(ServerWebExchange)}, from an in-process caller's own values. */
    private static Metadata authorizationOnly(Metadata callerMetadata, Map<String, List<String>> callerHeaders) {
        Metadata metadata = new Metadata();
        String auth = callerMetadata == null ? null : callerMetadata.get(AUTHORIZATION_KEY);
        if (auth == null || auth.isBlank()) {
            List<String> values = callerHeaders.get("Authorization");
            auth = values == null || values.isEmpty() ? null : values.get(0);
        }
        if (auth != null && !auth.isBlank()) {
            metadata.put(AUTHORIZATION_KEY, auth);
        }
        return metadata;
    }
}
