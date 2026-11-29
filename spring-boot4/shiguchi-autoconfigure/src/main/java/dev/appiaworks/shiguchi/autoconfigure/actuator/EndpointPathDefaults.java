package dev.appiaworks.shiguchi.autoconfigure.actuator;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.boot.EnvironmentPostProcessor;
import org.springframework.boot.SpringApplication;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.MapPropertySource;

/**
 * Keeps the gateway's actuator endpoints at their dashed URLs ({@code /actuator/gateway-traffic})
 * whatever their endpoint id. Spring Boot deprecates dashes in endpoint ids, so the ids move to
 * camelCase ({@code gatewayTraffic}), which would otherwise move the URLs too; this adds a
 * {@code management.endpoints.web.path-mapping} default per endpoint.
 *
 * <p>The defaults have the lowest precedence: a user's own
 * {@code management.endpoints.web.path-mapping.gateway-traffic} wins. Old configuration needs no
 * rewrite, because Boot compares endpoint ids without dashes or case: {@code gateway-traffic} in
 * {@code management.endpoints.web.exposure.include} or in a
 * {@code management.endpoint.gateway-traffic.*} key still matches the {@code gatewayTraffic}
 * endpoint.
 */
public class EndpointPathDefaults implements EnvironmentPostProcessor {

    static final String NAME = "shiguchiEndpointPathDefaults";
    static final String PREFIX = "management.endpoints.web.path-mapping.";

    /** The URL path of each gateway endpoint, as it was when the ids still had dashes. */
    static final List<String> PATHS = List.of(
            "gateway-bff-sessions",
            "gateway-cache",
            "gateway-discovery",
            "gateway-push",
            "gateway-refresh",
            "gateway-relationships",
            "gateway-routes",
            "gateway-traffic");

    @Override
    public void postProcessEnvironment(ConfigurableEnvironment environment, SpringApplication application) {
        if (environment.getPropertySources().contains(NAME)) return;
        Map<String, Object> defaults = new LinkedHashMap<>();
        // Keyed by the dashed form, so a user mapping under the same key replaces it.
        PATHS.forEach(path -> defaults.put(PREFIX + path, path));
        environment.getPropertySources().addLast(new MapPropertySource(NAME, defaults));
    }
}
