package dev.appiaworks.shiguchi.cursus;

import static org.assertj.core.api.Assertions.assertThat;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.security.Principal;
import org.assertj.core.api.InstanceOfAssertFactories;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.actuate.endpoint.SecurityContext;
import org.springframework.boot.actuate.endpoint.web.WebEndpointResponse;
import org.springframework.security.authentication.TestingAuthenticationToken;

@DisplayName("Push actuator endpoint writes with admin.role empty")
class PushEndpointNoRoleWriteTest {

    private final PushProperties props = new PushProperties();
    private final PushConnections connections = new PushConnections();
    private final PushEndpoint endpoint;

    PushEndpointNoRoleWriteTest() {
        PushProperties.Namespace orders = new PushProperties.Namespace();
        orders.setQos(Qos.AT_LEAST_ONCE);
        orders.setHistorySize(10);
        props.getNamespaces().put("orders", orders);
        MemoryPushBroker broker = new MemoryPushBroker();
        MemoryPushStore store = new MemoryPushStore();
        PushMetrics metrics = new PushMetrics(new SimpleMeterRegistry());
        PushPublisher publisher = new PushPublisher(props, store, broker, metrics);
        endpoint = new PushEndpoint(new PushReport(props, broker, store, metrics, connections, publisher), props);
    }

    @Test
    @DisplayName("GIVEN no admin role WHEN an unauthenticated caller publishes SHOULD respond 401 unauthenticated")
    void given_no_role_when_anonymous_publishes_should_respond_unauthorized() {
        WebEndpointResponse<Object> response = endpoint.publish("publish", "orders:1", "1", context(null));

        assertThat(response.getStatus()).isEqualTo(401);
        assertThat(response.getBody())
                .asInstanceOf(InstanceOfAssertFactories.MAP)
                .containsEntry("error", "unauthenticated");
    }

    @Test
    @DisplayName("GIVEN no admin role WHEN there is no security context at all SHOULD refuse a disconnect with 401")
    void given_no_role_when_no_context_deletes_should_respond_unauthorized() {
        PushConnections.Live live = connections.open("sse", null);

        assertThat(endpoint.delete("connections", live.id(), null, null).getStatus())
                .isEqualTo(401);
    }

    @Test
    @DisplayName("GIVEN no admin role WHEN an authenticated caller publishes SHOULD be accepted")
    void given_no_role_when_authenticated_publishes_should_respond_ok() {
        TestingAuthenticationToken alice = new TestingAuthenticationToken("alice", "pwd", "ROLE_USER");
        alice.setAuthenticated(true);

        WebEndpointResponse<Object> response = endpoint.publish("publish", "orders:1", "1", context(alice));

        assertThat(response.getStatus()).isEqualTo(200);
    }

    @Test
    @DisplayName("GIVEN no admin role WHEN an anonymous caller reads the configuration SHOULD still be served")
    void given_no_role_when_anonymous_reads_namespaces_should_respond_ok() {
        assertThat(endpoint.section(
                                "namespaces",
                                null,
                                null,
                                null,
                                null,
                                null,
                                null,
                                null,
                                null,
                                null,
                                null,
                                null,
                                context(null))
                        .getStatus())
                .isEqualTo(200);
    }

    private static SecurityContext context(Principal principal) {
        return new SecurityContext() {
            @Override
            public Principal getPrincipal() {
                return principal;
            }

            @Override
            public boolean isUserInRole(String role) {
                return false;
            }
        };
    }
}
