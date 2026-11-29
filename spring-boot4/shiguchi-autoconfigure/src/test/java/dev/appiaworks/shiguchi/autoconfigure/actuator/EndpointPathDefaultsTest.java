package dev.appiaworks.shiguchi.autoconfigure.actuator;

import static org.assertj.core.api.Assertions.assertThat;

import dev.appiaworks.shiguchi.cache.GatewayCacheEndpoint;
import dev.appiaworks.shiguchi.discovery.GatewayDiscoveryEndpoint;
import dev.appiaworks.shiguchi.refresh.GatewayRefreshController;
import dev.appiaworks.shiguchi.relationships.GatewayRelationshipsEndpoint;
import dev.appiaworks.shiguchi.routes.GatewayRoutesEndpoint;
import dev.appiaworks.shiguchi.traffic.GatewayTrafficEndpoint;
import java.util.Locale;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.actuate.autoconfigure.endpoint.EndpointAutoConfiguration;
import org.springframework.boot.actuate.autoconfigure.endpoint.web.WebEndpointAutoConfiguration;
import org.springframework.boot.actuate.endpoint.EndpointId;
import org.springframework.boot.actuate.endpoint.annotation.Endpoint;
import org.springframework.boot.actuate.endpoint.annotation.ReadOperation;
import org.springframework.boot.actuate.endpoint.web.PathMappedEndpoints;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ReactiveWebApplicationContextRunner;
import org.springframework.core.env.StandardEnvironment;

class EndpointPathDefaultsTest {

    private static final EndpointId TRAFFIC = EndpointId.of("gatewayTraffic");
    private static final EndpointId ROUTES = EndpointId.of("gatewayRoutes");

    private final ReactiveWebApplicationContextRunner runner = new ReactiveWebApplicationContextRunner()
            .withInitializer(ctx ->
                    new EndpointPathDefaults().postProcessEnvironment(ctx.getEnvironment(), new SpringApplication()))
            .withConfiguration(
                    AutoConfigurations.of(EndpointAutoConfiguration.class, WebEndpointAutoConfiguration.class))
            // Registered here, not through a @Configuration class: component scans in other tests
            // would pick one up, and its ids clash with the real gateway endpoints.
            .withBean(TrafficEndpoint.class)
            .withBean(RoutesEndpoint.class);

    @Test
    @DisplayName(
            "GIVEN camelCase gateway endpoint ids WHEN the defaults apply SHOULD keep each endpoint at its dashed URL")
    void given_camelCaseIds_when_defaultsApply_should_keepDashedUrls() {
        runner.withPropertyValues("management.endpoints.web.exposure.include=gatewayTraffic,gatewayRoutes")
                .run(context -> {
                    PathMappedEndpoints endpoints = context.getBean(PathMappedEndpoints.class);
                    assertThat(endpoints.getPath(TRAFFIC)).isEqualTo("/actuator/gateway-traffic");
                    assertThat(endpoints.getPath(ROUTES)).isEqualTo("/actuator/gateway-routes");
                });
    }

    @Test
    @DisplayName(
            "GIVEN an exposure list with the old dashed ids WHEN the context starts SHOULD still expose the camelCase endpoints")
    void given_oldDashedIdsInExposure_when_contextStarts_should_exposeEndpoints() {
        runner.withPropertyValues("management.endpoints.web.exposure.include=gateway-traffic,gateway-routes")
                .run(context -> {
                    PathMappedEndpoints endpoints = context.getBean(PathMappedEndpoints.class);
                    assertThat(endpoints.getPath(TRAFFIC)).isEqualTo("/actuator/gateway-traffic");
                    assertThat(endpoints.getPath(ROUTES)).isEqualTo("/actuator/gateway-routes");
                });
    }

    @Test
    @DisplayName(
            "GIVEN an old dashed per-endpoint access key WHEN the context starts SHOULD apply it to the camelCase endpoint")
    void given_oldDashedAccessKey_when_contextStarts_should_applyIt() {
        runner.withPropertyValues(
                        "management.endpoints.web.exposure.include=*",
                        "management.endpoint.gateway-traffic.access=NONE")
                .run(context -> {
                    PathMappedEndpoints endpoints = context.getBean(PathMappedEndpoints.class);
                    assertThat(endpoints.getEndpoint(TRAFFIC)).isNull();
                    assertThat(endpoints.getPath(ROUTES)).isEqualTo("/actuator/gateway-routes");
                });
    }

    @Test
    @DisplayName("GIVEN a user path mapping under the dashed id WHEN the context starts SHOULD use the user's path")
    void given_userMappingDashedKey_when_contextStarts_should_win() {
        runner.withPropertyValues(
                        "management.endpoints.web.exposure.include=*",
                        "management.endpoints.web.path-mapping.gateway-traffic=traffic")
                .run(context -> assertThat(
                                context.getBean(PathMappedEndpoints.class).getPath(TRAFFIC))
                        .isEqualTo("/actuator/traffic"));
    }

    @Test
    @DisplayName("GIVEN a user path mapping under the camelCase id WHEN the context starts SHOULD use the user's path")
    void given_userMappingCamelCaseKey_when_contextStarts_should_win() {
        runner.withPropertyValues(
                        "management.endpoints.web.exposure.include=*",
                        "management.endpoints.web.path-mapping.gatewayTraffic=traffic")
                .run(context -> assertThat(
                                context.getBean(PathMappedEndpoints.class).getPath(TRAFFIC))
                        .isEqualTo("/actuator/traffic"));
    }

    @Test
    @DisplayName(
            "GIVEN the post-processor runs twice WHEN processing the environment SHOULD add its defaults once, last")
    void given_runTwice_when_processing_should_addDefaultsOnceAtLowestPrecedence() {
        StandardEnvironment env = new StandardEnvironment();
        EndpointPathDefaults defaults = new EndpointPathDefaults();
        defaults.postProcessEnvironment(env, new SpringApplication());
        defaults.postProcessEnvironment(env, new SpringApplication());

        assertThat(env.getPropertySources().stream().filter(s -> s.getName().equals(EndpointPathDefaults.NAME)))
                .hasSize(1);
        assertThat(env.getPropertySources().stream()
                        .reduce((a, b) -> b)
                        .orElseThrow()
                        .getName())
                .isEqualTo(EndpointPathDefaults.NAME);
        assertThat(env.getProperty("management.endpoints.web.path-mapping.gateway-push"))
                .isEqualTo("gateway-push");
    }

    @ParameterizedTest
    @ValueSource(
            classes = {
                GatewayCacheEndpoint.class,
                GatewayDiscoveryEndpoint.class,
                GatewayRefreshController.class,
                GatewayRelationshipsEndpoint.class,
                GatewayRoutesEndpoint.class,
                GatewayTrafficEndpoint.class
            })
    @DisplayName(
            "GIVEN a gateway endpoint WHEN reading its id SHOULD be camelCase, which Boot accepts without a warning, with a dashed path default")
    void given_gatewayEndpoint_when_readingId_should_beCamelCaseWithDashedPathDefault(Class<?> type) {
        String id = type.getAnnotation(Endpoint.class).id();

        assertThat(id).matches("gateway[A-Z][a-zA-Z]*");
        String dashed = id.replaceAll("([A-Z])", "-$1").toLowerCase(Locale.ROOT);
        assertThat(EndpointPathDefaults.PATHS).contains(dashed);
        assertThat(EndpointId.of(dashed)).isEqualTo(EndpointId.of(id));
    }

    @Endpoint(id = "gatewayTraffic")
    static class TrafficEndpoint {
        @ReadOperation
        String read() {
            return "traffic";
        }
    }

    @Endpoint(id = "gatewayRoutes")
    static class RoutesEndpoint {
        @ReadOperation
        String read() {
            return "routes";
        }
    }
}
