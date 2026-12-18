package dev.appiaworks.protobuf.extras.serde;

import static org.assertj.core.api.Assertions.assertThat;

import java.lang.ref.SoftReference;
import java.lang.reflect.Field;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

@DisplayName("WeakKeyCache")
class WeakKeyCacheTest {

    @Test
    @DisplayName("GIVEN a soft value the collector cleared WHEN asking the size SHOULD not count it")
    void GIVEN_clearedSoftValue_WHEN_size_SHOULD_notCountIt() throws Exception {
        WeakKeyCache<Object, String> cache = WeakKeyCache.softValues();
        Object liveKey = new Object();
        Object deadValueKey = new Object();
        cache.put(liveKey, "live");
        cache.put(deadValueKey, "dead");

        clearSoftValueOf(cache);

        assertThat(cache.size()).isEqualTo(1);
        assertThat(cache.get(liveKey)).isEqualTo("live");
    }

    @SuppressWarnings("unchecked")
    private static void clearSoftValueOf(WeakKeyCache<Object, String> cache) throws Exception {
        Field field = WeakKeyCache.class.getDeclaredField("entries");
        field.setAccessible(true);
        Map<Object, Object> entries = (Map<Object, Object>) field.get(cache);
        for (Map.Entry<Object, Object> entry : entries.entrySet()) {
            if ("dead".equals(((SoftReference<?>) entry.getValue()).get())) {
                ((SoftReference<?>) entry.getValue()).clear();
            }
        }
    }
}
