package dev.appiaworks.shiguchi.ratelimit;

import static org.assertj.core.api.Assertions.assertThat;

import dev.appiaworks.shiguchi.config.InboundRateLimitConfig;
import java.net.InetSocketAddress;
import java.security.Principal;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import org.springframework.web.server.ServerWebExchange;

@DisplayName("DefaultRateLimitKeyResolver")
class DefaultRateLimitKeyResolverTest {

    private static InboundRateLimitConfig config(InboundRateLimitConfig.Key key) {
        var c = new InboundRateLimitConfig();
        c.setKey(key);
        return c;
    }

    private static ServerWebExchange exchange(String principal, String forwardedFor) {
        MockServerHttpRequest.BaseBuilder<?> request =
                MockServerHttpRequest.get("/v1/items").remoteAddress(new InetSocketAddress("192.168.1.9", 5555));
        if (forwardedFor != null) request.header("X-Forwarded-For", forwardedFor);
        MockServerWebExchange.Builder builder = MockServerWebExchange.builder(request.build());
        if (principal != null) builder.principal((Principal) () -> principal);
        return builder.build();
    }

    @Test
    @DisplayName("GIVEN PRINCIPAL_OR_IP WHEN the caller is authenticated SHOULD key on the user, else on the IP")
    void given_principalOrIp_when_resolving_should_preferPrincipal() {
        var resolver = new DefaultRateLimitKeyResolver(config(InboundRateLimitConfig.Key.PRINCIPAL_OR_IP));

        assertThat(resolver.resolve(exchange("alice", null)).block()).isEqualTo("user:alice");
        assertThat(resolver.resolve(exchange(null, null)).block()).isEqualTo("ip:192.168.1.9");
        assertThat(resolver.resolve(exchange("anonymousUser", null)).block()).isEqualTo("ip:192.168.1.9");
    }

    @Test
    @DisplayName("GIVEN PRINCIPAL WHEN the caller is anonymous SHOULD resolve nothing, so the request is not limited")
    void given_principalOnly_when_anonymous_should_resolveNothing() {
        var resolver = new DefaultRateLimitKeyResolver(config(InboundRateLimitConfig.Key.PRINCIPAL));

        assertThat(resolver.resolve(exchange("bob", null)).block()).isEqualTo("user:bob");
        assertThat(resolver.resolve(exchange(null, null)).blockOptional()).isEmpty();
    }

    @Test
    @DisplayName(
            "GIVEN IP and the default config WHEN X-Forwarded-For is present SHOULD ignore it and use the socket peer")
    void given_defaultConfig_when_forwardedForPresent_should_useSocketPeer() {
        var resolver = new DefaultRateLimitKeyResolver(config(InboundRateLimitConfig.Key.IP));

        assertThat(resolver.resolve(exchange("alice", "203.0.113.7")).block()).isEqualTo("ip:192.168.1.9");
    }

    @Test
    @DisplayName(
            "GIVEN client-ip-header is set WHEN the caller prepends a fake entry SHOULD key on the entry the proxy added")
    void given_clientIpHeader_when_callerForgesLeftmostEntry_should_useProxyAddedEntry() {
        var c = config(InboundRateLimitConfig.Key.IP);
        c.setClientIpHeader("X-Forwarded-For");
        var resolver = new DefaultRateLimitKeyResolver(c);

        assertThat(resolver.resolve(exchange(null, "1.2.3.4, 203.0.113.7")).block())
                .isEqualTo("ip:203.0.113.7");
        assertThat(resolver.resolve(exchange(null, "203.0.113.7")).block()).isEqualTo("ip:203.0.113.7");
        assertThat(resolver.resolve(exchange(null, null)).block()).isEqualTo("ip:192.168.1.9");
    }

    @Test
    @DisplayName(
            "GIVEN trusted-proxies is 2 WHEN X-Forwarded-For has three entries SHOULD key on the second from the right")
    void given_twoTrustedProxies_when_resolving_should_skipOneHop() {
        var c = config(InboundRateLimitConfig.Key.IP);
        c.setClientIpHeader("X-Forwarded-For");
        c.setTrustedProxies(2);
        var resolver = new DefaultRateLimitKeyResolver(c);

        assertThat(resolver.resolve(exchange(null, "9.9.9.9, 203.0.113.7, 10.0.0.1"))
                        .block())
                .isEqualTo("ip:203.0.113.7");
    }
}
