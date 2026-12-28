package dev.appiaworks.shiguchi.gateway;

import dev.appiaworks.shiguchi.authz.AuthorizationRequest;
import dev.appiaworks.shiguchi.authz.GatewayAuthorizer;
import dev.appiaworks.shiguchi.authz.GatewayPolicy;
import dev.appiaworks.shiguchi.authz.ScopeGatewayAuthorizer;
import dev.appiaworks.shiguchi.authz.ThrottledException;
import dev.appiaworks.shiguchi.logging.LogThrottle;
import dev.appiaworks.shiguchi.routing.RouteDefinition;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/**
 * Resolves the current caller from the reactive {@link SecurityContext} and hands the decision to
 * the configured {@link GatewayAuthorizer}.
 *
 * <p>This type is the single call site the REST and GraphQL surfaces use; it exists so that
 * reading the security context — the one piece every authorizer needs and none should have to
 * repeat — happens in exactly one place. The policy itself lives in the {@code GatewayAuthorizer}
 * bean, which defaults to {@code ScopeGatewayAuthorizer} and can be replaced to add per-object
 * authorization.
 *
 * <p>A denial surfaces as {@link org.springframework.security.access.AccessDeniedException}, which
 * Spring Security's {@code ServerAccessDeniedHandler} translates to HTTP 403.
 */
@Component
public class GatewayAuthorizationEnforcer implements SmartInitializingSingleton {

    /** Sentinel for "no security context present" — isAuthenticated() returns false. */
    private static final Authentication NO_AUTH = new UsernamePasswordAuthenticationToken("anon", null);

    private static final Logger log = LoggerFactory.getLogger(GatewayAuthorizationEnforcer.class);
    private static final LogThrottle warnings = new LogThrottle();

    private final GatewayAuthorizer authorizer;
    private final ObjectProvider<GatewayPolicy> policies;

    private volatile boolean startupComplete;
    private volatile boolean prototypePolicies;
    private volatile List<GatewayPolicy> resolvedChain;

    public GatewayAuthorizationEnforcer(GatewayAuthorizer authorizer) {
        this(authorizer, null);
    }

    @Autowired
    public GatewayAuthorizationEnforcer(GatewayAuthorizer authorizer, ObjectProvider<GatewayPolicy> policies) {
        this.authorizer = authorizer;
        this.policies = policies;
    }

    @Override
    public void afterSingletonsInstantiated() {
        startupComplete = true;
    }

    /**
     * Authorize a route with no request inputs attached.
     *
     * <p>Sufficient for the default scope check. Per-object authorizers need the inputs, so
     * surfaces should prefer {@link #enforce(RouteDefinition, Map, String)}.
     */
    public Mono<Void> enforce(RouteDefinition route) {
        return enforce(route, Map.of(), null);
    }

    /**
     * Authorize a route together with the request inputs a per-object authorizer needs.
     *
     * @param route the matched route
     * @param arguments normalised request inputs (REST: path vars + query params; GraphQL: field
     *     arguments). May be empty, never null.
     * @param body raw REST request body, or null on surfaces that have none
     */
    public Mono<Void> enforce(RouteDefinition route, Map<String, Object> arguments, String body) {
        return enforce(route, arguments, body, Map.of(), null);
    }

    /**
     * Authorize a route, also handing the authorizer and the {@link GatewayPolicy} chain the request
     * headers ({@code authorization} and {@code cookie} are removed) and the surface.
     *
     * <p>The authorizer decides first; when it allows, every policy runs in order and all must pass.
     * A policy that errors with anything other than {@link AccessDeniedException} or
     * {@link ThrottledException}, or returns null, denies.
     */
    public Mono<Void> enforce(
            RouteDefinition route,
            Map<String, Object> arguments,
            String body,
            Map<String, List<String>> headers,
            AuthorizationRequest.Surface surface) {
        return ReactiveSecurityContextHolder.getContext()
                .map(SecurityContext::getAuthentication)
                .defaultIfEmpty(NO_AUTH)
                .flatMap(auth -> {
                    AuthorizationRequest request =
                            new AuthorizationRequest(route, auth, arguments, body, headers, surface);
                    return authorizer.authorize(request).then(Mono.defer(() -> runPolicies(request)));
                });
    }

    /**
     * Whether the decision to serve a request can depend on who asks beyond the route's own scopes
     * and rules: a {@code GatewayAuthorizer} other than the default {@link ScopeGatewayAuthorizer}
     * is in place, or at least one {@link GatewayPolicy} bean exists. A cache that answers before
     * {@link #enforce} runs must then not share an entry between callers.
     */
    public boolean decidesPerCaller() {
        if (authorizer != null && authorizer.getClass() != ScopeGatewayAuthorizer.class) return true;
        return !chain().isEmpty();
    }

    private Mono<Void> runPolicies(AuthorizationRequest request) {
        List<GatewayPolicy> chain = chain();
        if (chain.isEmpty()) return Mono.empty();
        return Flux.fromIterable(chain)
                .concatMap(policy -> check(policy, request))
                .then();
    }

    /**
     * The policy beans in order. Looking them up costs reflection and a bean-name scan, so the list is
     * kept, but only once startup has finished (before that a bean still in creation is left out) and
     * only if a second lookup returns the same instances, which prototype beans do not.
     */
    private List<GatewayPolicy> chain() {
        if (policies == null) return List.of();
        List<GatewayPolicy> resolved = resolvedChain;
        if (resolved != null) return resolved;
        List<GatewayPolicy> found = policies.orderedStream().toList();
        if (startupComplete && !prototypePolicies) {
            if (sameInstances(found, policies.orderedStream().toList())) {
                resolvedChain = found;
            } else {
                prototypePolicies = true;
            }
        }
        return found;
    }

    private static boolean sameInstances(List<GatewayPolicy> first, List<GatewayPolicy> second) {
        if (first.size() != second.size()) return false;
        for (int i = 0; i < first.size(); i++) {
            if (first.get(i) != second.get(i)) return false;
        }
        return true;
    }

    private static Mono<Void> check(GatewayPolicy policy, AuthorizationRequest request) {
        Mono<Void> result;
        try {
            result = policy.check(request);
        } catch (RuntimeException e) {
            return failClosed(policy, e);
        }
        if (result == null) {
            return failClosed(policy, new NullPointerException("check returned null"));
        }
        return result.onErrorResume(e -> {
            if (e instanceof AccessDeniedException || e instanceof ThrottledException) {
                return Mono.error(e);
            }
            return failClosed(policy, e);
        });
    }

    private static Mono<Void> failClosed(GatewayPolicy policy, Throwable cause) {
        if (cause instanceof AccessDeniedException || cause instanceof ThrottledException) {
            return Mono.error(cause);
        }
        warnings.warn(
                log,
                "GatewayPolicy {} failed; denying the request",
                policy.getClass().getName(),
                cause);
        return Mono.error(new AccessDeniedException("Denied: policy check failed"));
    }
}
