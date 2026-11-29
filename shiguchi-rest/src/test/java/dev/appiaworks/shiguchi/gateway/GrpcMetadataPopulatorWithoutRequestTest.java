package dev.appiaworks.shiguchi.gateway;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

import dev.appiaworks.shiguchi.config.GatewayProperties;
import dev.appiaworks.shiguchi.routing.RouteDefinition;
import io.grpc.Metadata;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.authentication.TestingAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.authority.AuthorityUtils;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import reactor.core.publisher.Mono;

@DisplayName("GrpcMetadataPopulator for a call made without an HTTP request")
class GrpcMetadataPopulatorWithoutRequestTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(5);

    private static final Metadata.Key<String> AUTHORIZATION =
            Metadata.Key.of("authorization", Metadata.ASCII_STRING_MARSHALLER);
    private static final Metadata.Key<String> PRINCIPAL =
            Metadata.Key.of("x-principal", Metadata.ASCII_STRING_MARSHALLER);
    private static final Metadata.Key<String> TENANT = Metadata.Key.of("x-tenant", Metadata.ASCII_STRING_MARSHALLER);

    private final AtomicInteger asked = new AtomicInteger();
    private final AtomicReference<RouteDefinition> askedRoute = new AtomicReference<>();
    private final AtomicReference<Metadata> askedMetadata = new AtomicReference<>();

    /** A source that can answer without a request. */
    private UpstreamCredentialSource answering(String value) {
        return new UpstreamCredentialSource() {
            @Override
            public Mono<String> authorization(ServerHttpRequest request, Authentication authentication) {
                return Mono.error(new AssertionError("the request method must not be asked"));
            }

            @Override
            public Mono<String> authorizationWithoutRequest(
                    Authentication authentication, RouteDefinition route, Metadata callerMetadata) {
                asked.incrementAndGet();
                askedRoute.set(route);
                askedMetadata.set(callerMetadata);
                return Mono.justOrEmpty(value);
            }
        };
    }

    /** A source written for HTTP requests only: it keeps the refusing default. */
    private UpstreamCredentialSource requestOnly() {
        return (request, authentication) -> {
            asked.incrementAndGet();
            return Mono.just("Bearer from-request");
        };
    }

    private static GrpcMetadataPopulator populator(UpstreamCredentialSource source) {
        DefaultListableBeanFactory factory = new DefaultListableBeanFactory();
        factory.registerSingleton("source", source);
        return new GrpcMetadataPopulator(
                new GatewayProperties(), factory.getBeanProvider(UpstreamCredentialSource.class));
    }

    private static Authentication alice() {
        TestingAuthenticationToken alice = new TestingAuthenticationToken("alice", null, List.of());
        alice.setAuthenticated(true);
        return alice;
    }

    private static Mono<Metadata> build(
            GrpcMetadataPopulator populator,
            Metadata callerMetadata,
            Map<String, List<String>> headers,
            RouteDefinition route,
            Authentication auth) {
        Mono<Metadata> metadata = populator.buildWithoutRequest(callerMetadata, headers, route);
        return auth == null ? metadata : metadata.contextWrite(ReactiveSecurityContextHolder.withAuthentication(auth));
    }

    private static Metadata tenant() {
        Metadata metadata = new Metadata();
        metadata.put(TENANT, "acme");
        metadata.put(PRINCIPAL, "spoofed");
        return metadata;
    }

    @Test
    @DisplayName("GIVEN an authenticated caller without its own credential WHEN building SHOULD send the source's"
            + " credential, naming the route and the caller's metadata")
    void GIVEN_authenticatedCaller_WHEN_building_SHOULD_sendSourceCredential() {
        RouteDefinition route = mock(RouteDefinition.class);

        Metadata metadata = build(populator(answering("Bearer exchanged")), tenant(), Map.of(), route, alice())
                .block(TIMEOUT);

        assertThat(metadata.get(AUTHORIZATION)).isEqualTo("Bearer exchanged");
        assertThat(metadata.get(PRINCIPAL)).isEqualTo("alice");
        assertThat(asked).hasValue(1);
        assertThat(askedRoute.get()).isSameAs(route);
        assertThat(askedMetadata.get().get(TENANT)).isEqualTo("acme");
        assertThat(askedMetadata.get().containsKey(PRINCIPAL)).isFalse();
        assertThat(askedMetadata.get().containsKey(AUTHORIZATION)).isFalse();
    }

    @Test
    @DisplayName("GIVEN the source answers empty WHEN building SHOULD send no authorization")
    void GIVEN_sourceAnswersEmpty_WHEN_building_SHOULD_sendNoAuthorization() {
        Metadata metadata =
                build(populator(answering(null)), null, null, null, alice()).block(TIMEOUT);

        assertThat(metadata.containsKey(AUTHORIZATION)).isFalse();
        assertThat(metadata.get(PRINCIPAL)).isEqualTo("alice");
        assertThat(asked).hasValue(1);
    }

    @Test
    @DisplayName("GIVEN a source that needs the request WHEN an authenticated caller builds SHOULD fail the call,"
            + " not send it without a credential")
    void GIVEN_requestOnlySource_WHEN_authenticatedCallerBuilds_SHOULD_fail() {
        GrpcMetadataPopulator populator = populator(requestOnly());

        assertThatThrownBy(() -> build(populator, null, null, null, alice()).block(TIMEOUT))
                .isInstanceOf(UnsupportedOperationException.class)
                .hasMessageContaining("authorizationWithoutRequest");
        // Every such call fails, not only the first (the WARN is logged once).
        assertThatThrownBy(() -> build(populator, null, null, null, alice()).block(TIMEOUT))
                .isInstanceOf(UnsupportedOperationException.class);
        assertThat(asked).hasValue(0);
    }

    @Test
    @DisplayName("GIVEN a source that needs the request WHEN an anonymous caller builds SHOULD not ask it")
    void GIVEN_requestOnlySource_WHEN_anonymousCallerBuilds_SHOULD_notAskIt() {
        Authentication anonymous = new AnonymousAuthenticationToken(
                "key", "anonymousUser", AuthorityUtils.createAuthorityList("ROLE_ANONYMOUS"));

        Metadata withToken =
                build(populator(requestOnly()), null, null, null, anonymous).block(TIMEOUT);
        Metadata withoutContext =
                build(populator(requestOnly()), null, null, null, null).block(TIMEOUT);

        assertThat(withToken.containsKey(AUTHORIZATION)).isFalse();
        assertThat(withoutContext.containsKey(AUTHORIZATION)).isFalse();
        assertThat(withoutContext.get(PRINCIPAL)).isEqualTo("anonymous");
    }

    @Test
    @DisplayName("GIVEN the caller's own authorization in its metadata or headers WHEN building SHOULD forward it"
            + " and never ask the source")
    void GIVEN_ownAuthorization_WHEN_building_SHOULD_forwardItAndNotAskSource() {
        Metadata own = new Metadata();
        own.put(AUTHORIZATION, "Bearer own-metadata");

        Metadata fromMetadata =
                build(populator(requestOnly()), own, Map.of(), null, alice()).block(TIMEOUT);
        Metadata fromHeaders = build(
                        populator(requestOnly()),
                        null,
                        Map.of("Authorization", List.of("Bearer own-header")),
                        null,
                        alice())
                .block(TIMEOUT);

        assertThat(fromMetadata.get(AUTHORIZATION)).isEqualTo("Bearer own-metadata");
        assertThat(fromHeaders.get(AUTHORIZATION)).isEqualTo("Bearer own-header");
        assertThat(asked).hasValue(0);
    }
}
