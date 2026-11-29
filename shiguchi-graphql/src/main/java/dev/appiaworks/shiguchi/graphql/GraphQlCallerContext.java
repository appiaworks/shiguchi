package dev.appiaworks.shiguchi.graphql;

import dev.appiaworks.protobuf.extras.api.ApiStatus;

/**
 * Keys an in-process caller uses to hand the gateway its caller context. An in-process caller is
 * code that runs a GraphQL operation through Spring's {@code ExecutionGraphQlService} instead of
 * over HTTP or a WebSocket. Such an operation has no HTTP request, so the gateway cannot read the
 * forwarded headers or the {@code Authorization} header from one.
 *
 * <p>Put the values in the operation's Reactor context or in its {@code GraphQLContext}:
 *
 * <pre>{@code
 * Metadata metadata = new Metadata();
 * metadata.put(Metadata.Key.of("x-tenant", Metadata.ASCII_STRING_MARSHALLER), "acme");
 * service.execute(request)
 *         .contextWrite(ctx -> ctx.put(GraphQlCallerContext.METADATA, metadata))
 *         .contextWrite(ReactiveSecurityContextHolder.withAuthentication(caller));
 * }</pre>
 *
 * <p>The keys are plain strings. Reading them does not load spring-graphql or Spring Security
 * OAuth2 classes.
 */
@ApiStatus(value = ApiStatus.Status.EXPERIMENTAL, since = "1.0.0")
public final class GraphQlCallerContext {

    /**
     * An {@code io.grpc.Metadata} copied onto every gRPC call the operation makes. The gateway
     * always sets {@code x-principal} itself, from the security context, and drops the caller's
     * value. An {@code authorization} entry is forwarded the way an HTTP request's own
     * {@code Authorization} header is: the gateway does not consult the credential source for that
     * call.
     */
    public static final String METADATA = "dev.appiaworks.shiguchi.graphql.GraphQlCallerContext.METADATA";

    /**
     * A {@code Map<String, List<String>>} of request headers, read as if the operation had come
     * over HTTP. Authorization rules that match on headers see these values. Only the headers in
     * {@code shiguchi.client.forward-headers}, plus the tracing headers, are copied onto the gRPC
     * calls, and an {@code Authorization} header counts as the caller's own credential. Names are
     * matched case-insensitively.
     */
    public static final String HEADERS = "dev.appiaworks.shiguchi.graphql.GraphQlCallerContext.HEADERS";

    /**
     * GraphQL-context key under which a WebSocket operation carries the bearer token its
     * {@code connection_init} payload sent. The gateway sets this key; callers do not.
     */
    static final String SOCKET_TOKEN = "dev.appiaworks.shiguchi.graphql.ConnectionInitAuthInterceptor.TOKEN";

    /**
     * GraphQL-context marker that the operation did not arrive over HTTP or a WebSocket. The gateway
     * sets it.
     */
    static final String IN_PROCESS = "dev.appiaworks.shiguchi.graphql.GraphQlCallerContext.IN_PROCESS";

    private GraphQlCallerContext() {}
}
