package dev.appiaworks.shiguchi.graphql;

import com.github.benmanes.caffeine.cache.Ticker;
import dev.appiaworks.shiguchi.cache.store.CacheManagers;
import dev.appiaworks.shiguchi.config.CacheProvider;
import dev.appiaworks.shiguchi.config.DataLoaderConfig;
import dev.appiaworks.shiguchi.config.GatewayProperties;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.function.Consumer;
import org.springframework.beans.factory.BeanFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.cache.metrics.CacheMetricsRegistrar;
import org.springframework.cache.Cache;
import org.springframework.cache.CacheManager;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;

/** The {@link DataLoaderCaches} bean the batch-loader pipeline and the application share. */
@Configuration
@ConditionalOnProperty(prefix = "shiguchi.graphql", name = "enabled", matchIfMissing = true)
class DataLoaderCachesConfiguration {

    @Bean
    @ConditionalOnMissingBean(DataLoaderCaches.class)
    DataLoaderCaches shiguchiDataLoaderCaches(
            GatewayProperties properties,
            BeanFactory beanFactory,
            Environment environment,
            ObjectProvider<MeterRegistry> meters,
            ObjectProvider<SpringCacheMetricsBinder> springMetrics) {
        DataLoaderConfig config = properties.getGraphql().getDataLoader();
        CacheManager cacheManager = config.getCacheProvider() == CacheProvider.SPRING
                ? CacheManagers.resolve(
                        beanFactory, config.getCacheManager(), "shiguchi.graphql.data-loader.cache-manager")
                : null;
        return new DataLoaderCaches(
                config,
                cacheManager,
                environment.getProperty("spring.application.name"),
                meters.getIfUnique(),
                springMetrics.getIfAvailable(),
                Ticker.systemTicker(),
                System::currentTimeMillis);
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
