package dev.appiaworks.shiguchi.cache.store;

import org.springframework.beans.factory.BeanFactory;
import org.springframework.beans.factory.NoSuchBeanDefinitionException;
import org.springframework.cache.Cache;
import org.springframework.cache.CacheManager;

/** Finds the {@link CacheManager} and the cache a SPRING-provider cache was configured with. */
public final class CacheManagers {

    private CacheManagers() {}

    /**
     * The {@link CacheManager} bean named {@code name}, else the primary or only one.
     *
     * @param property the property that names it, for the startup error
     * @throws IllegalStateException when there is no such bean
     */
    public static CacheManager resolve(BeanFactory beanFactory, String name, String property) {
        if (name != null && !name.isBlank()) {
            try {
                return beanFactory.getBean(name, CacheManager.class);
            } catch (NoSuchBeanDefinitionException e) {
                throw new IllegalStateException(
                        property + " names the bean '" + name + "', but there is no CacheManager bean of that name", e);
            }
        }
        CacheManager manager = beanFactory.getBeanProvider(CacheManager.class).getIfUnique();
        if (manager == null) {
            throw new IllegalStateException("A cache provider is SPRING but there is no unique CacheManager bean:"
                    + " enable caching (@EnableCaching with spring.cache.type), mark one @Primary, or name one"
                    + " with " + property);
        }
        return manager;
    }

    /**
     * The cache {@code cacheName} of {@code manager}.
     *
     * @param property the property that names it, for the startup error
     * @throws IllegalStateException when the manager has no such cache
     */
    public static Cache cache(CacheManager manager, String cacheName, String property) {
        Cache cache = manager.getCache(cacheName);
        if (cache == null) {
            throw new IllegalStateException("The CacheManager has no cache " + cacheName + " (" + property
                    + "); list it in spring.cache.cache-names or let the manager create caches on demand");
        }
        return cache;
    }
}
