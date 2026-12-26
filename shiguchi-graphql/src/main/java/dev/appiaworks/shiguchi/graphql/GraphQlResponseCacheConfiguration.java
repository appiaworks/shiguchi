package dev.appiaworks.shiguchi.graphql;

import dev.appiaworks.protobuf.extras.api.ApiStatus;
import dev.appiaworks.shiguchi.cache.store.CacheManagers;
import dev.appiaworks.shiguchi.cache.store.SpringCacheStore;
import dev.appiaworks.shiguchi.config.CacheProvider;
import dev.appiaworks.shiguchi.config.GatewayProperties;
import dev.appiaworks.shiguchi.config.GraphQlConfig;
import dev.appiaworks.shiguchi.gateway.GatewayAuthorizationEnforcer;
import dev.appiaworks.shiguchi.routing.GrpcRouteRegistry;
import graphql.ExecutionResult;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Clock;
import java.util.Objects;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.BeanFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.cache.Cache;
import org.springframework.cache.CacheManager;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import org.springframework.util.unit.DataSize;

/**
 * Registers the GraphQL response cache when {@code shiguchi.graphql.response-cache.enabled} is
 * set: the cache itself (a {@code SchemaReloadListener}) and the {@code WebGraphQlInterceptor}
 * that serves from it. With {@code provider: SPRING} the entries go to the Spring cache
 * {@code cache-name} of the {@code CacheManager} {@code cache-manager} (the only one when unset).
 * Nothing is created while the property is off, the default.
 */
@Configuration
@ConditionalOnProperty(prefix = "shiguchi.graphql", name = "enabled", matchIfMissing = true)
@ApiStatus(value = ApiStatus.Status.EXPERIMENTAL, since = "0.20.0")
public class GraphQlResponseCacheConfiguration {

    private static final Logger log = LoggerFactory.getLogger(GraphQlResponseCacheConfiguration.class);
    private static final long DEFAULT_MAX_ENTRIES = new GraphQlConfig.ResponseCacheConfig().getMaxEntries();
    private static final DataSize DEFAULT_MAX_SIZE = new GraphQlConfig.ResponseCacheConfig().getMaxSize();

    @Bean
    @ConditionalOnProperty(prefix = "shiguchi.graphql.response-cache", name = "enabled")
    GraphQlResponseCache graphQlResponseCache(
            GatewayProperties properties,
            GrpcRouteRegistry registry,
            ObjectProvider<MeterRegistry> meters,
            ObjectProvider<GatewayAuthorizationEnforcer> enforcer,
            ObjectProvider<LoaderAuthorization> loaders,
            BeanFactory beanFactory,
            Environment environment) {
        GraphQlConfig.ResponseCacheConfig config = properties.getGraphql().getResponseCache();
        Clock clock = Clock.systemUTC();
        MeterRegistry meterRegistry = meters.getIfAvailable();
        SpringCacheStore<ExecutionResult> remote = null;
        if (config.getProvider() == CacheProvider.SPRING) {
            CacheManager manager = CacheManagers.resolve(
                    beanFactory, config.getCacheManager(), "shiguchi.graphql.response-cache.cache-manager");
            Cache cache =
                    CacheManagers.cache(manager, config.getCacheName(), "shiguchi.graphql.response-cache.cache-name");
            remote = new SpringCacheStore<>(
                    cache,
                    environment.getProperty("spring.application.name"),
                    ExecutionResultCodec.INSTANCE,
                    DataLoaderCaches.errors(config.getCacheName(), meterRegistry),
                    clock::millis);
            if (config.getMaxEntries() != DEFAULT_MAX_ENTRIES) {
                log.warn(
                        "shiguchi.graphql.response-cache.max-entries={} bounds only the parsed documents with"
                                + " provider SPRING; the cache manager bounds the cached responses",
                        config.getMaxEntries());
            }
            if (!Objects.equals(config.getMaxSize(), DEFAULT_MAX_SIZE)) {
                log.warn(
                        "shiguchi.graphql.response-cache.max-size={} does not apply with provider SPRING; the cache"
                                + " manager bounds the cached responses",
                        config.getMaxSize());
            }
        }
        return new GraphQlResponseCache(
                config,
                registry,
                meterRegistry,
                clock,
                () -> {
                    GatewayAuthorizationEnforcer e = enforcer.getIfAvailable();
                    if (e != null && e.decidesPerCaller()) return true;
                    // a nested load is authorized apart from the root fields, and a hit skips that too
                    LoaderAuthorization nested = loaders.getIfAvailable();
                    return nested != null && nested.protectsLoads();
                },
                remote,
                null);
    }

    @Bean
    @ConditionalOnProperty(prefix = "shiguchi.graphql.response-cache", name = "enabled")
    GraphQlResponseCacheInterceptor graphQlResponseCacheInterceptor(GraphQlResponseCache cache) {
        return new GraphQlResponseCacheInterceptor(cache);
    }
}
