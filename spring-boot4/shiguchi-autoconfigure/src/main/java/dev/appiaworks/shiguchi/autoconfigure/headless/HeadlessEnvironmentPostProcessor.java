package dev.appiaworks.shiguchi.autoconfigure.headless;

import java.util.Map;
import org.springframework.boot.EnvironmentPostProcessor;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.WebApplicationType;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.MapPropertySource;

/**
 * Lets the gateway start without a web server ({@code spring.main.web-application-type=none}, or
 * {@code SpringApplication.setWebApplicationType(NONE)}), as a batch job or stream consumer that
 * only enriches: Spring Cloud Gateway's WebFlux server is switched off by default there, since its
 * auto-configuration needs the web server's properties. The default has the lowest precedence, so
 * an explicit {@code spring.cloud.gateway.server.webflux.enabled} still wins.
 */
public class HeadlessEnvironmentPostProcessor implements EnvironmentPostProcessor {

    static final String NAME = "shiguchiHeadlessDefaults";
    static final String SCG_ENABLED = "spring.cloud.gateway.server.webflux.enabled";

    @Override
    public void postProcessEnvironment(ConfigurableEnvironment environment, SpringApplication application) {
        String type = environment.getProperty("spring.main.web-application-type");
        boolean headless = application.getWebApplicationType() == WebApplicationType.NONE
                || "none".equalsIgnoreCase(type == null ? null : type.trim());
        if (headless && !environment.getPropertySources().contains(NAME)) {
            environment.getPropertySources().addLast(new MapPropertySource(NAME, Map.of(SCG_ENABLED, "false")));
        }
    }
}
