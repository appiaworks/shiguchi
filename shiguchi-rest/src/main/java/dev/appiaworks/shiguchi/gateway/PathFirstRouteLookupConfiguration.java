package dev.appiaworks.shiguchi.gateway;

import org.springframework.beans.factory.support.AbstractBeanDefinition;
import org.springframework.beans.factory.support.BeanDefinitionRegistryPostProcessor;
import org.springframework.beans.factory.support.RootBeanDefinition;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.context.annotation.Bean;

/**
 * Replaces SCG's handler mapping with {@link PathFirstRoutePredicateHandlerMapping}.
 *
 * <p>Only the definition SCG's own auto-configuration registered is replaced, so an application that
 * turns SCG off, excludes it or defines its own handler mapping is left as it was. A condition on a
 * {@code @Bean} method cannot say that: it would have to hold both before and after SCG's.
 */
@ConditionalOnClass(
        name = {
            "org.springframework.web.reactive.DispatcherHandler",
            "org.springframework.cloud.gateway.handler.RoutePredicateHandlerMapping"
        })
public class PathFirstRouteLookupConfiguration {

    static final String BEAN_NAME = "routePredicateHandlerMapping";

    static final String SCG_CONFIGURATION = "org.springframework.cloud.gateway.config.GatewayAutoConfiguration";

    @Bean
    static BeanDefinitionRegistryPostProcessor pathFirstRouteLookup() {
        return registry -> {
            if (!registry.containsBeanDefinition(BEAN_NAME)
                    || !SCG_CONFIGURATION.equals(
                            registry.getBeanDefinition(BEAN_NAME).getFactoryBeanName())) {
                return;
            }
            // A factory method, not an instance supplier, which AOT processing cannot write out.
            var definition = new RootBeanDefinition(PathFirstRoutePredicateHandlerMapping.class);
            definition.setFactoryMethodName("create");
            definition.setAutowireMode(AbstractBeanDefinition.AUTOWIRE_CONSTRUCTOR);
            registry.removeBeanDefinition(BEAN_NAME);
            registry.registerBeanDefinition(BEAN_NAME, definition);
        };
    }
}
