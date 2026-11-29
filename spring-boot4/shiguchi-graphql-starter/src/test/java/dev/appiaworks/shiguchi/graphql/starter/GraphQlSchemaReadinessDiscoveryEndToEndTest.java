package dev.appiaworks.shiguchi.graphql.starter;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.appiaworks.shiguchi.graphql.Enricher;
import dev.appiaworks.shiguchi.graphql.GraphQlSchemaReadiness;
import io.grpc.Server;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.SpringBootConfiguration;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.cloud.client.DefaultServiceInstance;
import org.springframework.cloud.client.ServiceInstance;
import org.springframework.cloud.client.discovery.DiscoveryClient;
import org.springframework.context.annotation.Bean;

/**
 * {@link GraphQlSchemaReadiness} with discovery auto-registration and no {@code shiguchi.services}:
 * the registry lists an opted-in backend that is down when the context starts, so readiness waits
 * for the first registry sync and then for that service. Once the backend starts, the next sync
 * loads it and {@code await} returns.
 */
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.NONE,
        properties = {
            "shiguchi.ui.enabled=false",
            "shiguchi.openapi.enabled=false",
            "shiguchi.discovery.auto-register.enabled=true",
            "shiguchi.discovery.auto-register.interval=300ms"
        })
@DisplayName("GraphQL schema readiness with discovery auto-registration end to end (Boot 4)")
class GraphQlSchemaReadinessDiscoveryEndToEndTest {

    /** Reserved before the gateway starts; the backend binds it only later in the test. */
    private static final int BACKEND_PORT = GraphQlSchemaReadinessEndToEndTest.freePort();

    private static volatile Server backend;

    @SpringBootConfiguration
    @EnableAutoConfiguration
    static class TestApp {

        /** One opted-in gRPC service, "shop", on a port nothing listens on until the test starts it. */
        @Bean
        DiscoveryClient registry() {
            ServiceInstance shop = new DefaultServiceInstance(
                    "shop-1",
                    "shop",
                    "localhost",
                    BACKEND_PORT,
                    false,
                    Map.of("shiguchi.expose", "true", "grpc-port", String.valueOf(BACKEND_PORT)));
            return new DiscoveryClient() {
                @Override
                public String description() {
                    return "test registry";
                }

                @Override
                public List<ServiceInstance> getInstances(String serviceId) {
                    return "shop".equals(serviceId) ? List.of(shop) : List.of();
                }

                @Override
                public List<String> getServices() {
                    return List.of("shop");
                }
            };
        }
    }

    @AfterAll
    static void stop() {
        if (backend != null) backend.shutdownNow();
    }

    @Autowired
    private GraphQlSchemaReadiness readiness;

    @Autowired
    private Enricher enricher;

    @Test
    @DisplayName(
            "GIVEN an auto-registered backend down at startup WHEN it comes up and await returns SHOULD have its type"
                    + " in the schema")
    void given_autoRegisteredBackendDown_when_awaitReturns_should_haveType() throws InterruptedException {
        // Phase 1: no configured service, but the registry's service has not loaded.
        assertThat(readiness.isReady()).isFalse();
        long deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos();
        while (!readiness.pending().equals(List.of("shop")) && System.nanoTime() < deadline) {
            Thread.sleep(50);
        }
        assertThat(readiness.pending()).as("after the first sync").containsExactly("shop");
        assertThat(readiness.isReady()).isFalse();
        assertThatThrownBy(() -> readiness.await(Duration.ofMillis(200)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("shop");

        // Phase 2: the backend appears; a later sync loads it and rebuilds the schema.
        backend = GraphQlSchemaReadinessEndToEndTest.startBackend(BACKEND_PORT);
        readiness.await(Duration.ofSeconds(60));

        assertThat(readiness.isReady()).isTrue();
        assertThat(readiness.pending()).isEmpty();
        assertThat(enricher.plan("Order").select("id").build()).isNotNull();
    }
}
