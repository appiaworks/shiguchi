package dev.appiaworks.shiguchi.gateway;

import dev.appiaworks.protobuf.extras.api.ApiStatus;
import dev.appiaworks.shiguchi.routing.RouteDefinition;
import io.grpc.Metadata;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.security.core.Authentication;
import reactor.core.publisher.Mono;

/**
 * Supplies the upstream {@code authorization} metadata for a caller who was authenticated without
 * an {@code Authorization} header, by a session cookie for example. {@link GrpcMetadataPopulator}
 * asks it only when the inbound {@code Authorization} header is blank and the security context
 * holds an authenticated, non-anonymous caller; a request carrying its own header always forwards
 * that header, and the source is never called for it.
 *
 * <p>At most one bean of this type may exist; two fail startup.
 *
 * <h2>Contract</h2>
 * <ul>
 *   <li>Return the full header value, scheme included ({@code "Bearer …"}), or an empty
 *       {@code Mono} to send no {@code authorization} key.</li>
 *   <li>An error fails the call: the gateway does not fall back to sending it without a
 *       credential.</li>
 *   <li>A call made without an HTTP request (an in-process GraphQL operation) asks
 *       {@link #authorizationWithoutRequest}, whose default refuses and so fails the call; override
 *       it when the source can answer without the request.</li>
 *   <li>Never block. Implementations run on Netty event-loop threads, on every call from such a
 *       caller.</li>
 * </ul>
 */
@FunctionalInterface
@ApiStatus(value = ApiStatus.Status.STABLE, since = "0.29.0")
public interface UpstreamCredentialSource {

    /**
     * The {@code authorization} value to send upstream for this caller.
     *
     * @param request the inbound request, which carries no {@code Authorization} header
     * @param authentication the caller, authenticated and not anonymous
     * @return the header value, or empty for none
     */
    Mono<String> authorization(ServerHttpRequest request, Authentication authentication);

    /**
     * The {@code authorization} value to send upstream for this caller and the route being called.
     * Sources that send a different credential per backend (a token exchange) override this one;
     * the default ignores the route and calls
     * {@link #authorization(ServerHttpRequest, Authentication)}.
     *
     * @param request the inbound request, which carries no {@code Authorization} header
     * @param authentication the caller, authenticated and not anonymous
     * @param route the route the call is for, or {@code null} where the caller does not know it
     *     (some GraphQL paths)
     * @return the header value, or empty for none
     */
    default Mono<String> authorization(
            ServerHttpRequest request, Authentication authentication, RouteDefinition route) {
        return authorization(request, authentication);
    }

    /**
     * The {@code authorization} value to send upstream for a call made without an HTTP request: a
     * GraphQL operation run in-process through Spring's {@code ExecutionGraphQlService}. Asked on the
     * same terms as the request methods: the caller supplied no {@code authorization} of its own and
     * is authenticated and not anonymous.
     *
     * <p>The default refuses with {@link UnsupportedOperationException}, which fails the call: a
     * source written for HTTP requests may need the request, and a caller it should have spoken for
     * must not reach the backend without its credential. The gateway logs one {@code WARN} per source
     * class when that happens. A source that does not read the request overrides this method, usually
     * by returning what it returns for a request.
     *
     * @param authentication the caller, authenticated and not anonymous
     * @param route the route the call is for, or {@code null} where the caller does not know it
     * @param callerMetadata the metadata the caller supplied for the call (empty when none); it
     *     carries no {@code authorization} entry
     * @return the header value, or empty for none
     */
    default Mono<String> authorizationWithoutRequest(
            Authentication authentication, RouteDefinition route, Metadata callerMetadata) {
        return Mono.error(new UnsupportedOperationException(getClass().getName()
                + " cannot supply an upstream credential without an HTTP request; override"
                + " UpstreamCredentialSource.authorizationWithoutRequest"));
    }
}
