package dev.appiaworks.shiguchi.graphql;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import dev.appiaworks.shiguchi.config.GatewayProperties;
import dev.appiaworks.shiguchi.config.ServiceDefinition;
import dev.appiaworks.shiguchi.routing.GrpcRouteRegistry;
import dev.appiaworks.shiguchi.routing.ServiceEndpointContext;
import dev.appiaworks.shiguchi.routing.ServiceLoadStatus;
import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

@DisplayName("GraphQlSchemaReadiness")
class GraphQlSchemaReadinessTest {

    private final GrpcRouteRegistry registry = mock(GrpcRouteRegistry.class);

    private static GatewayProperties properties(String... services) {
        GatewayProperties properties = new GatewayProperties();
        for (String name : services) {
            ServiceDefinition svc = new ServiceDefinition();
            svc.setName(name);
            properties.getServices().add(svc);
        }
        return properties;
    }

    private void loaded(String service) {
        when(registry.contextByServiceName(service)).thenReturn(Optional.of(mock(ServiceEndpointContext.class)));
    }

    private void missing(String service) {
        when(registry.contextByServiceName(service)).thenReturn(Optional.empty());
    }

    private GraphQlSchemaReadiness readiness(String... services) {
        return new GraphQlSchemaReadiness(properties(services), registry, new ServiceLoadStatus());
    }

    @Test
    @DisplayName("GIVEN no configured service WHEN the context has started SHOULD be ready at once")
    void GIVEN_noConfiguredService_WHEN_started_SHOULD_beReady() {
        GraphQlSchemaReadiness readiness = readiness();

        readiness.afterSingletonsInstantiated();

        assertThat(readiness.isReady()).isTrue();
        assertThat(readiness.ready().toFuture()).isCompleted();
        readiness.await(Duration.ofMillis(1));
    }

    @Test
    @DisplayName(
            "GIVEN every configured service loaded at startup WHEN the context has started SHOULD complete ready()")
    void GIVEN_allLoadedAtStartup_WHEN_started_SHOULD_completeReady() {
        loaded("orders");
        loaded("customers");
        GraphQlSchemaReadiness readiness = readiness("orders", "customers");

        readiness.afterSingletonsInstantiated();

        assertThat(readiness.isReady()).isTrue();
        assertThat(readiness.pending()).isEmpty();
        assertThat(readiness.ready().toFuture()).isCompleted();
    }

    @Test
    @DisplayName(
            "GIVEN a service deferred past startup WHEN the context has started SHOULD not be ready, and once it loads and the schema is rebuilt SHOULD complete ready()")
    void GIVEN_deferredService_WHEN_loadedAndRebuilt_SHOULD_completeReady() {
        loaded("orders");
        missing("customers");
        GraphQlSchemaReadiness readiness = readiness("orders", "customers");
        AtomicBoolean completed = new AtomicBoolean();
        readiness.ready().subscribe(null, null, () -> completed.set(true));

        readiness.afterSingletonsInstantiated();
        assertThat(readiness.isReady()).isFalse();
        assertThat(readiness.pending()).containsExactly("customers");
        assertThat(completed).isFalse();

        loaded("customers");
        readiness.schemaRebuilt();

        assertThat(readiness.isReady()).isTrue();
        assertThat(completed).isTrue();
    }

    @Test
    @DisplayName("GIVEN a service that never loads WHEN await times out SHOULD throw naming the pending service")
    void GIVEN_serviceNeverLoads_WHEN_awaitTimesOut_SHOULD_throwNamingPendingService() {
        loaded("orders");
        missing("customers");
        GraphQlSchemaReadiness readiness = readiness("orders", "customers");
        readiness.afterSingletonsInstantiated();

        assertThatThrownBy(() -> readiness.await(Duration.ofMillis(50)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("customers")
                .hasMessageNotContaining("orders");
    }

    @Test
    @DisplayName("GIVEN a ready schema WHEN a service is lost later SHOULD stay ready")
    void GIVEN_readySchema_WHEN_serviceLostLater_SHOULD_stayReady() {
        loaded("orders");
        GraphQlSchemaReadiness readiness = readiness("orders");
        readiness.afterSingletonsInstantiated();

        missing("orders");
        readiness.schemaRebuilt();

        assertThat(readiness.isReady()).isTrue();
        assertThat(readiness.pending()).containsExactly("orders");
    }

    @Test
    @DisplayName(
            "GIVEN a provider with a readiness WHEN the schema reloads SHOULD re-evaluate readiness after the rebuild")
    void GIVEN_providerWithReadiness_WHEN_schemaReloads_SHOULD_reevaluateAfterRebuild() {
        missing("customers");
        GraphQlSchemaReadiness readiness = readiness("customers");
        readiness.afterSingletonsInstantiated();
        GraphQlSchemaBuilder builder = mock(GraphQlSchemaBuilder.class);
        when(builder.getGeneratedSdl()).thenReturn("type Query { hello: String }");
        GatewaySchemaProvider provider = new GatewaySchemaProvider(builder);
        provider.setReadiness(readiness);

        loaded("customers");
        provider.onSchemaReloaded();

        assertThat(readiness.isReady()).isTrue();
    }
}
