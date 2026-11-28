package dev.appiaworks.shiguchi.graphql;

import com.github.benmanes.caffeine.cache.Ticker;
import dev.appiaworks.shiguchi.config.CacheProvider;
import dev.appiaworks.shiguchi.config.DataLoaderConfig;
import dev.appiaworks.shiguchi.config.GatewayProperties;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.function.Consumer;
import org.springframework.beans.factory.BeanFactory;
import org.springframework.beans.factory.NoSuchBeanDefinitionException;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.cache.metrics.CacheMetricsRegistrar;
import org.springframework.cache.Cache;
import org.springframework.cache.CacheManager;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** The {@link DataLoaderCaches} bean the batch-loader pipeline and the application share. */
@Configuration
@ConditionalOnProperty(prefix = "shiguchi.graphql", name = "enabled", matchIfMissing = true)
class DataLoaderCachesConfiguration {

    @Bean
    @ConditionalOnMissingBean(DataLoaderCaches.class)
    DataLoaderCaches shiguchiDataLoaderCaches(
            GatewayProperties properties,
            BeanFactory beanFactory,
            ObjectProvider<MeterRegistry> meters,
            ObjectProvider<SpringCacheMetricsBinder> springMetrics) {
        DataLoaderConfig config = properties.getGraphql().getDataLoader();
        CacheManager cacheManager = config.getCacheProvider() == CacheProvider.SPRING
                ? cacheManager(beanFactory, config.getCacheManager())
                : null;
        return new DataLoaderCaches(
                config, cacheManager, meters.getIfUnique(), springMetrics.getIfAvailable(), Ticker.systemTicker());
    }

    /** The named {@link CacheManager}, else the primary or only one; fails when the SPRING provider has none. */
    static CacheManager cacheManager(BeanFactory beanFactory, String name) {
        if (name != null && !name.isBlank()) {
            try {
                return beanFactory.getBean(name, CacheManager.class);
            } catch (NoSuchBeanDefinitionException e) {
                throw new IllegalStateException(
                        "shiguchi.graphql.data-loader.cache-manager names the bean '" + name
                                + "', but there is no CacheManager bean of that name",
                        e);
            }
        }
        CacheManager manager = beanFactory.getBeanProvider(CacheManager.class).getIfUnique();
        if (manager == null) {
            throw new IllegalStateException("shiguchi.graphql.data-loader.cache-provider is SPRING but there is no"
                    + " unique CacheManager bean: enable caching (@EnableCaching with spring.cache.type), mark one"
                    + " @Primary, or name one with shiguchi.graphql.data-loader.cache-manager");
        }
        return manager;
    }

    /** Binds a Spring cache's metrics; present when Spring Boot's cache metrics are. */
    interface SpringCacheMetricsBinder extends Consumer<Cache> {}

    @Configuration
    @ConditionalOnClass(name = "org.springframework.boot.cache.metrics.CacheMetricsRegistrar")
    static class BootCacheMetrics {
        @Bean
        SpringCacheMetricsBinder shiguchiSpringCacheMetricsBinder(ObjectProvider<CacheMetricsRegistrar> registrar) {
            return cache -> {
                CacheMetricsRegistrar r = registrar.getIfAvailable();
                if (r != null) r.bindCacheToRegistry(cache);
            };
        }
    }
}
