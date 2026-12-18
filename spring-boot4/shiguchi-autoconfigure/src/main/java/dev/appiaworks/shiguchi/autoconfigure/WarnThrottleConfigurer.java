package dev.appiaworks.shiguchi.autoconfigure;

import dev.appiaworks.shiguchi.config.GatewayProperties;
import dev.appiaworks.shiguchi.config.WarnThrottleConfig;
import dev.appiaworks.shiguchi.logging.LogThrottle;
import org.springframework.beans.factory.InitializingBean;

/** Applies {@code shiguchi.warn-throttle.*} to the process-wide {@link LogThrottle} setting at startup. */
final class WarnThrottleConfigurer implements InitializingBean {

    private final GatewayProperties properties;

    WarnThrottleConfigurer(GatewayProperties properties) {
        this.properties = properties;
    }

    @Override
    public void afterPropertiesSet() {
        WarnThrottleConfig config = properties.getWarnThrottle();
        LogThrottle.configure(config.isEnabled(), config.getBurst(), config.getWindow());
    }
}
