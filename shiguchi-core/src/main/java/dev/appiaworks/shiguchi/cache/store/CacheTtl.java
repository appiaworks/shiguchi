package dev.appiaworks.shiguchi.cache.store;

import java.lang.reflect.Method;
import java.time.Duration;

/**
 * Whether a Spring cache gives its entries a TTL, read reflectively so core needs no Redis dependency.
 * Knows {@code RedisCache} (its {@code RedisCacheConfiguration}'s TTL function, else its fixed TTL)
 * and unwraps a {@code TransactionAwareCacheDecorator}; anything else is unknown.
 */
final class CacheTtl {

    private CacheTtl() {}

    /** True when entries expire, false when they never do, null when it cannot tell. */
    static Boolean expires(org.springframework.cache.Cache cache) {
        try {
            Object target = cache;
            Method unwrap = method(target, "getTargetCache");
            if (unwrap != null && target.getClass().getSimpleName().equals("TransactionAwareCacheDecorator")) {
                target = unwrap.invoke(target);
            }
            Method configuration = method(target, "getCacheConfiguration");
            if (configuration == null) return null;
            Object config = configuration.invoke(target);
            Duration ttl = null;
            Method function = method(config, "getTtlFunction");
            if (function != null) {
                Object ttlFunction = function.invoke(config);
                Method timeToLive = ttlFunction.getClass().getMethod("getTimeToLive", Object.class, Object.class);
                timeToLive.setAccessible(true);
                ttl = (Duration) timeToLive.invoke(ttlFunction, "shiguchi:ttl-probe", "");
            } else {
                Method fixed = method(config, "getTtl");
                if (fixed != null) ttl = (Duration) fixed.invoke(config);
            }
            if (ttl == null) return null;
            return !ttl.isZero() && !ttl.isNegative();
        } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
            return null;
        }
    }

    private static Method method(Object target, String name) {
        if (target == null) return null;
        try {
            return target.getClass().getMethod(name);
        } catch (NoSuchMethodException e) {
            return null;
        }
    }
}
