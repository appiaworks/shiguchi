package dev.appiaworks.shiguchi.ratelimit;

import dev.appiaworks.shiguchi.config.ForwardedClientIp;
import dev.appiaworks.shiguchi.config.InboundRateLimitConfig;
import java.net.InetSocketAddress;
import java.security.Principal;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;

/**
 * Keys per {@code shiguchi.rate-limit.key}: the authenticated principal's name ({@code
 * user:<name>}), the client IP ({@code ip:<address>}: the client entry of {@code client-ip-header}, counted from the right past {@code trusted-proxies},
 * when set and present, else the socket peer), or the principal with the IP as fallback. Spring
 * Security's anonymous principal does not count as authenticated.
 */
public class DefaultRateLimitKeyResolver implements RateLimitKeyResolver {

    private final InboundRateLimitConfig.Key key;
    private final String clientIpHeader;
    private final int trustedProxies;

    public DefaultRateLimitKeyResolver(InboundRateLimitConfig config) {
        this.key = config.getKey() == null ? InboundRateLimitConfig.Key.PRINCIPAL_OR_IP : config.getKey();
        this.clientIpHeader =
                config.getClientIpHeader() == null || config.getClientIpHeader().isBlank()
                        ? null
                        : config.getClientIpHeader();
        this.trustedProxies = config.getTrustedProxies();
    }

    @Override
    public Mono<String> resolve(ServerWebExchange exchange) {
        return switch (key) {
            case IP -> Mono.justOrEmpty(ip(exchange.getRequest()));
            case PRINCIPAL -> principal(exchange);
            case PRINCIPAL_OR_IP ->
                principal(exchange).switchIfEmpty(Mono.defer(() -> Mono.justOrEmpty(ip(exchange.getRequest()))));
        };
    }

    private static Mono<String> principal(ServerWebExchange exchange) {
        return exchange.getPrincipal()
                .map(Principal::getName)
                .filter(name -> name != null && !name.isBlank() && !"anonymousUser".equals(name))
                .map(name -> "user:" + name);
    }

    /** {@code ip:<address>}, or null when neither the header nor the socket says. */
    String ip(ServerHttpRequest request) {
        if (clientIpHeader != null) {
            String client = ForwardedClientIp.pick(request.getHeaders().get(clientIpHeader), trustedProxies);
            if (client != null) return "ip:" + client;
        }
        InetSocketAddress remote = request.getRemoteAddress();
        return remote != null && remote.getAddress() != null
                ? "ip:" + remote.getAddress().getHostAddress()
                : null;
    }
}
