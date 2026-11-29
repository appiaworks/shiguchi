package dev.appiaworks.shiguchi.gateway;

import dev.appiaworks.protobuf.extras.api.ApiStatus;
import dev.appiaworks.shiguchi.config.GatewayProperties;
import dev.appiaworks.shiguchi.routing.RouteDefinition;
import io.grpc.Metadata;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;

/**
 * Builds gRPC call Metadata from the current reactive SecurityContext and HTTP headers.
 *
 * <p>Always propagates:
 * <ul>
 *   <li>{@code x-principal}: authenticated principal name (or "anonymous")</li>
 *   <li>{@code authorization}: Bearer token from the Authorization header (OAuth2/JWT passthrough)</li>
 * </ul>
 *
 * <p>Additionally copies every header listed in {@code shiguchi.client.forward-headers}
 * from the inbound HTTP request onto the outbound metadata (case-insensitive match, metadata
 * keys lowercased) â€” correlation IDs, tenant IDs, custom trace headers. {@code x-principal} and
 * {@code authorization} are never copied that way, even when listed: the gateway sets both itself,
 * and gRPC's {@code Metadata.get} returns the last value, so a copied caller header would win.
 *
 * <p>A caller authenticated without an {@code Authorization} header (by a session cookie, say)
 * gets its {@code authorization} from the {@link UpstreamCredentialSource} bean, when there is one.
 *
 * <p>The result is passed to ReactiveGrpcDispatcher for every outbound gRPC call, enabling
 * backend services to perform their own authorization checks. To replace the propagation
 * logic, register a subclass bean marked {@code @Primary}.
 */
@Component
@ApiStatus(value = ApiStatus.Status.STABLE, since = "0.14.0")
public class GrpcMetadataPopulator {

    private static final Logger log = LoggerFactory.getLogger(GrpcMetadataPopulator.class);

    private static final Metadata.Key<String> PRINCIPAL_KEY =
            Metadata.Key.of("x-principal", Metadata.ASCII_STRING_MARSHALLER);
    private static final Metadata.Key<String> AUTHORIZATION_KEY =
            Metadata.Key.of("authorization", Metadata.ASCII_STRING_MARSHALLER);

    /**
     * Well-known distributed-tracing headers forwarded when
     * {@code shiguchi.client.forward-tracing-headers} is on (the default): W3C, B3,
     * and the common cloud/proxy request-id headers.
     */
    private static final List<String> TRACING_HEADERS = List.of(
            "traceparent",
            "tracestate",
            "b3",
            "x-b3-traceid",
            "x-b3-spanid",
            "x-b3-parentspanid",
            "x-b3-sampled",
            "x-b3-flags",
            "x-request-id",
            "x-amzn-trace-id",
            "x-cloud-trace-context");

    private final List<String> forwardHeaders;

    /** Null when no {@link UpstreamCredentialSource} bean exists. */
    private final UpstreamCredentialSource credentialSource;

    /** Whether the source's refusal to answer without a request was logged. */
    private final AtomicBoolean warnedNoRequest = new AtomicBoolean();

    /**
     * Whether a metadata key is one of the tracing headers, which differ on every request and say
     * nothing about who is calling — the response cache leaves them out of its per-caller key.
     */
    public static boolean isTracingHeader(String key) {
        return TRACING_HEADERS.contains(key.toLowerCase(Locale.ROOT));
    }

    public GrpcMetadataPopulator(GatewayProperties properties) {
        this(properties, (UpstreamCredentialSource) null);
    }

    /**
     * The constructor Spring uses: as {@link #GrpcMetadataPopulator(GatewayProperties)}, plus the
     * {@link UpstreamCredentialSource} bean when one exists.
     *
     * @throws IllegalStateException when more than one source bean exists
     */
    @Autowired
    @ApiStatus(value = ApiStatus.Status.EXPERIMENTAL, since = "0.14.0")
    public GrpcMetadataPopulator(GatewayProperties properties, ObjectProvider<UpstreamCredentialSource> sources) {
        this(properties, single(sources));
    }

    private static UpstreamCredentialSource single(ObjectProvider<UpstreamCredentialSource> sources) {
        List<UpstreamCredentialSource> all = sources.stream().toList();
        if (all.size() > 1) {
            throw new IllegalStateException("At most one UpstreamCredentialSource bean may exist, found "
                    + all.stream().map(s -> s.getClass().getName()).toList());
        }
        return all.isEmpty() ? null : all.get(0);
    }

    private GrpcMetadataPopulator(GatewayProperties properties, UpstreamCredentialSource credentialSource) {
        this.credentialSource = credentialSource;
        this.forwardHeaders = forwardedHeaderNames(properties);
    }

    /**
     * The lowercase names of the request headers copied onto the outbound call's metadata: the
     * tracing headers (when {@code shiguchi.client.forward-tracing-headers} is on),
     * {@code shiguchi.client.forward-headers}, and the headers version routing reads. Never
     * {@code x-principal} or {@code authorization}: the gateway sets both itself.
     *
     * <p>Shared with the servlet flavour of the embedded UI, which builds its metadata without
     * this reactive class. Logs a warning for each configured name the gateway sets itself.
     */
    @ApiStatus(value = ApiStatus.Status.EXPERIMENTAL, since = "0.15.0")
    public static List<String> forwardedHeaderNames(GatewayProperties properties) {
        var headers = new java.util.LinkedHashSet<String>();
        if (properties.getClient().isForwardTracingHeaders()) {
            headers.addAll(TRACING_HEADERS);
        }
        for (String header : properties.getClient().getForwardHeaders()) {
            if (header == null || header.isBlank()) continue;
            String name = header.trim().toLowerCase(Locale.ROOT);
            if (isGatewaySet(name)) {
                log.warn(
                        "shiguchi.client.forward-headers lists '{}', which the gateway sets itself; the caller's"
                                + " value is not forwarded",
                        name);
            } else {
                headers.add(name);
            }
        }
        // The headers version routing reads (services[].versions.sticky-header / preview-header)
        // must reach the call's metadata for the load balancer to see them. Names the gateway sets
        // itself are never copied from the request: a caller's own x-principal header would
        // otherwise travel next to the authenticated one.
        for (var service : properties.getServices()) {
            var versions = service.getVersions();
            if (versions == null) continue;
            for (String header : new String[] {versions.getStickyHeader(), versions.getPreviewHeader()}) {
                if (header == null || header.isBlank()) continue;
                String name = header.trim().toLowerCase(Locale.ROOT);
                if (!isGatewaySet(name)) headers.add(name);
            }
        }
        return List.copyOf(headers);
    }

    private static boolean isGatewaySet(String name) {
        return name.equals("x-principal") || name.equals("authorization");
    }

    /**
     * Whether an {@link UpstreamCredentialSource} bean decides the upstream {@code authorization}
     * for callers without an {@code Authorization} header. Where one does (a BFF session, a token
     * exchange), a credential the caller supplied some other way is not forwarded in its place.
     */
    @ApiStatus(value = ApiStatus.Status.EXPERIMENTAL, since = "0.26.0")
    public boolean hasCredentialSource() {
        return credentialSource != null;
    }

    /** Builds metadata from an HTTP request â€” used by ShiguchiFilter (REST path). */
    public Mono<Metadata> build(ServerHttpRequest request) {
        return build(request, null);
    }

    /**
     * As {@link #build(ServerHttpRequest)}, naming the route the call is for so a credential source
     * that sends a credential per backend (a token exchange) can choose it. {@code route} may be
     * {@code null} where the caller does not know it.
     */
    @ApiStatus(value = ApiStatus.Status.EXPERIMENTAL, since = "0.24.0")
    public Mono<Metadata> build(ServerHttpRequest request, RouteDefinition route) {
        if (credentialSource == null) {
            return ReactiveSecurityContextHolder.getContext()
                    .map(SecurityContext::getAuthentication)
                    .map(auth -> auth != null ? auth.getName() : "anonymous")
                    .defaultIfEmpty("anonymous")
                    .map(principal -> metadata(request, principal, null));
        }
        return ReactiveSecurityContextHolder.getContext()
                .mapNotNull(SecurityContext::getAuthentication)
                .flatMap(auth -> {
                    String authHeader = request.getHeaders().getFirst("Authorization");
                    if ((authHeader != null && !authHeader.isBlank()) || !isCaller(auth)) {
                        return Mono.just(metadata(request, auth.getName(), null));
                    }
                    return credentialSource
                            .authorization(request, auth, route)
                            .map(credential -> metadata(request, auth.getName(), credential))
                            .switchIfEmpty(Mono.fromSupplier(() -> metadata(request, auth.getName(), null)));
                })
                .switchIfEmpty(Mono.fromSupplier(() -> metadata(request, "anonymous", null)));
    }

    /** Authenticated and not Spring's anonymous token: someone the source may speak for. */
    private static boolean isCaller(Authentication auth) {
        return auth.isAuthenticated() && !(auth instanceof AnonymousAuthenticationToken);
    }

    /** {@code credential} is sent only when the request carries no Authorization header. */
    private Metadata metadata(ServerHttpRequest request, String principal, String credential) {
        Metadata metadata = new Metadata();
        metadata.put(PRINCIPAL_KEY, principal);
        String authHeader = request.getHeaders().getFirst("Authorization");
        if (authHeader != null && !authHeader.isBlank()) {
            metadata.put(AUTHORIZATION_KEY, authHeader);
        } else if (credential != null && !credential.isBlank()) {
            metadata.put(AUTHORIZATION_KEY, credential);
        }
        for (String header : forwardHeaders) {
            String value = request.getHeaders().getFirst(header);
            if (value != null && !value.isBlank()) {
                metadata.put(Metadata.Key.of(header, Metadata.ASCII_STRING_MARSHALLER), value);
            }
        }
        return metadata;
    }

    /**
     * Builds metadata for a call made without an HTTP request, such as a GraphQL operation run
     * in-process through Spring's {@code ExecutionGraphQlService}. The rules match
     * {@link #build(ServerHttpRequest, RouteDefinition)}, with the caller's values in place of the
     * request's:
     *
     * <ul>
     *   <li>{@code x-principal} comes from the security context; a caller's own value is dropped.
     *   <li>{@code callerMetadata} is copied onto the call.
     *   <li>The headers in {@code shiguchi.client.forward-headers}, and the tracing headers, are
     *       copied from {@code callerHeaders} unless {@code callerMetadata} already has the key.
     *   <li>An {@code authorization} entry in {@code callerMetadata}, else an {@code Authorization}
     *       header in {@code callerHeaders}, is the caller's own credential and is forwarded.
     *   <li>Without one, an authenticated, non-anonymous caller's credential comes from
     *       {@link UpstreamCredentialSource#authorizationWithoutRequest}, when a source exists. An
     *       error from it fails the call, including the default's refusal, which is logged once.
     * </ul>
     *
     * @param callerMetadata metadata the caller supplied, or {@code null}
     * @param callerHeaders headers the caller supplied, matched case-insensitively, or {@code null}
     * @param route the route the call is for, or {@code null} where the caller does not know it
     */
    @ApiStatus(value = ApiStatus.Status.EXPERIMENTAL, since = "1.0.0")
    public Mono<Metadata> buildWithoutRequest(
            Metadata callerMetadata, Map<String, List<String>> callerHeaders, RouteDefinition route) {
        Map<String, List<String>> headers = callerHeaders == null ? Map.of() : callerHeaders;
        if (credentialSource == null) {
            return ReactiveSecurityContextHolder.getContext()
                    .map(SecurityContext::getAuthentication)
                    .map(auth -> auth != null ? auth.getName() : "anonymous")
                    .defaultIfEmpty("anonymous")
                    .map(principal -> metadata(callerMetadata, headers, principal, null));
        }
        return ReactiveSecurityContextHolder.getContext()
                .mapNotNull(SecurityContext::getAuthentication)
                .flatMap(auth -> {
                    if (hasCallerAuthorization(callerMetadata, headers) || !isCaller(auth)) {
                        return Mono.just(metadata(callerMetadata, headers, auth.getName(), null));
                    }
                    Metadata supplied = metadata(callerMetadata, Map.of(), auth.getName(), null);
                    supplied.removeAll(PRINCIPAL_KEY);
                    return credentialSource
                            .authorizationWithoutRequest(auth, route, supplied)
                            .doOnError(UnsupportedOperationException.class, this::warnOnce)
                            .map(credential -> metadata(callerMetadata, headers, auth.getName(), credential))
                            .switchIfEmpty(
                                    Mono.fromSupplier(() -> metadata(callerMetadata, headers, auth.getName(), null)));
                })
                .switchIfEmpty(Mono.fromSupplier(() -> metadata(callerMetadata, headers, "anonymous", null)));
    }

    /** Whether the caller supplied its own {@code authorization}, in its metadata or headers. */
    private static boolean hasCallerAuthorization(Metadata callerMetadata, Map<String, List<String>> headers) {
        return (callerMetadata != null && hasText(callerMetadata.get(AUTHORIZATION_KEY)))
                || hasText(firstHeader(headers, "authorization"));
    }

    private void warnOnce(UnsupportedOperationException e) {
        if (warnedNoRequest.compareAndSet(false, true)) {
            log.warn(
                    "{} cannot supply an upstream credential for a call made without an HTTP request (an"
                            + " in-process GraphQL operation); such calls by an authenticated caller fail until it"
                            + " overrides UpstreamCredentialSource.authorizationWithoutRequest",
                    credentialSource.getClass().getName());
        }
    }

    /** As {@link #metadata(ServerHttpRequest, String, String)}, from a caller's own values. */
    private Metadata metadata(
            Metadata callerMetadata, Map<String, List<String>> headers, String principal, String credential) {
        Metadata metadata = new Metadata();
        if (callerMetadata != null) {
            metadata.merge(callerMetadata);
            metadata.removeAll(PRINCIPAL_KEY);
        }
        metadata.put(PRINCIPAL_KEY, principal);
        if (!hasText(metadata.get(AUTHORIZATION_KEY))) {
            metadata.removeAll(AUTHORIZATION_KEY);
            String authHeader = firstHeader(headers, "authorization");
            if (hasText(authHeader)) {
                metadata.put(AUTHORIZATION_KEY, authHeader);
            } else if (hasText(credential)) {
                metadata.put(AUTHORIZATION_KEY, credential);
            }
        }
        for (String header : forwardHeaders) {
            Metadata.Key<String> key = Metadata.Key.of(header, Metadata.ASCII_STRING_MARSHALLER);
            if (metadata.containsKey(key)) continue;
            String value = firstHeader(headers, header);
            if (hasText(value)) {
                metadata.put(key, value);
            }
        }
        return metadata;
    }

    private static String firstHeader(Map<String, List<String>> headers, String name) {
        for (Map.Entry<String, List<String>> entry : headers.entrySet()) {
            if (entry.getKey() != null
                    && entry.getKey().equalsIgnoreCase(name)
                    && entry.getValue() != null
                    && !entry.getValue().isEmpty()) {
                return entry.getValue().get(0);
            }
        }
        return null;
    }

    private static boolean hasText(String value) {
        return value != null && !value.isBlank();
    }
}
