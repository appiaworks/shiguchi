package dev.appiaworks.shiguchi.config;

/** Where a Shiguchi data cache keeps its entries. */
public enum CacheProvider {
    /** An in-memory Caffeine cache per gateway instance, sized and timed by Shiguchi's own properties. */
    SHIGUCHI,
    /**
     * A cache of the application's Spring {@code CacheManager} (Caffeine, Redis, ...), configured
     * through {@code spring.cache.*} or the manager itself. Shiguchi's TTLs still apply (each entry
     * carries its own lifetimes); its entry and size bounds do not: the manager bounds the cache.
     */
    SPRING
}
