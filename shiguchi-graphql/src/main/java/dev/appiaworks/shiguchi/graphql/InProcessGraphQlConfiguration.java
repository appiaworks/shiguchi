package dev.appiaworks.shiguchi.graphql;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.graphql.ExecutionGraphQlService;

/**
 * Wraps the {@link ExecutionGraphQlService} bean in {@link InProcessExecutionGraphQlService}. The
 * bean is wrapped after it is initialised rather than replaced, so Spring Boot's own service, with
 * its data loader registrars, stays the one that runs.
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(prefix = "shiguchi.graphql", name = "enabled", matchIfMissing = true)
class InProcessGraphQlConfiguration {

    @Bean
    static BeanPostProcessor gatewayInProcessGraphQlServicePostProcessor(
            ObjectProvider<GraphQlLimitsInterceptor> limits) {
        return new BeanPostProcessor() {
            @Override
            public Object postProcessAfterInitialization(Object bean, String beanName) {
                if (bean instanceof ExecutionGraphQlService service
                        && !(bean instanceof InProcessExecutionGraphQlService)) {
                    return new InProcessExecutionGraphQlService(service, limits::getIfAvailable);
                }
                return bean;
            }
        };
    }
}
