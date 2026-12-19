package dev.appiaworks.shiguchi.cursus.jdbc;

import static org.assertj.core.api.Assertions.assertThat;

import dev.appiaworks.shiguchi.cursus.PushEvent;
import dev.appiaworks.shiguchi.cursus.PushProperties;
import dev.appiaworks.shiguchi.cursus.Topic;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.stream.IntStream;
import javax.sql.DataSource;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Flux;

@DisplayName("JdbcPushStore append holds the sequence row lock for as few statements as the database allows (H2)")
class JdbcPushStoreAppendLockTest {

    private static DataSource logging(DataSource target, List<String> sql) {
        return (DataSource) Proxy.newProxyInstance(
                DataSource.class.getClassLoader(), new Class<?>[] {DataSource.class}, (proxy, method, args) -> {
                    Object result = call(method, target, args);
                    if (!method.getName().equals("getConnection")) return result;
                    return Proxy.newProxyInstance(
                            java.sql.Connection.class.getClassLoader(),
                            new Class<?>[] {java.sql.Connection.class},
                            (cp, cm, cargs) -> {
                                if (cm.getName().equals("prepareStatement")) sql.add((String) cargs[0]);
                                Object r = call(cm, result, cargs);
                                if (!cm.getName().equals("createStatement")) return r;
                                return Proxy.newProxyInstance(
                                        java.sql.Statement.class.getClassLoader(),
                                        new Class<?>[] {java.sql.Statement.class},
                                        (sp, sm, sargs) -> {
                                            if (sm.getName().startsWith("execute")
                                                    && sargs != null
                                                    && sargs.length > 0
                                                    && sargs[0] instanceof String q) sql.add(q);
                                            return call(sm, r, sargs);
                                        });
                            });
                });
    }

    private static Object call(java.lang.reflect.Method method, Object target, Object[] args) throws Throwable {
        try {
            return method.invoke(target, args);
        } catch (InvocationTargetException e) {
            throw e.getCause();
        }
    }

    private static PushEvent event(int n) {
        return new PushEvent(
                Topic.parse("orders:1"), null, ("{\"n\":" + n + "}").getBytes(), null, null, Instant.now());
    }

    @Test
    @DisplayName(
            "GIVEN H2 WHEN an event is appended THEN the sequence is bumped and read in one statement, then the row is inserted")
    void given_h2_when_appending_should_mintTheIdInOneStatement() {
        List<String> sql = new CopyOnWriteArrayList<>();
        PushProperties.Jdbc config = new PushProperties.Jdbc();
        config.setTable("push_event_lock_test");
        config.setSweepInterval(Duration.ZERO);
        config.setTrimEvery(1000);
        JdbcPushStore store = new JdbcPushStore(logging(JdbcTestDatabase.H2.dataSource("AppendLockTest"), sql), config);
        store.afterPropertiesSet();
        try {
            sql.clear();
            store.append(event(0), 100, Duration.ZERO).block(Duration.ofSeconds(10));

            assertThat(sql).hasSize(2);
            assertThat(sql.get(0)).contains("push_event_lock_test_seq").contains("last_id + 1");
            assertThat(sql.get(1)).startsWith("INSERT INTO push_event_lock_test");
        } finally {
            store.destroy();
        }
    }

    @Test
    @DisplayName("GIVEN concurrent appends WHEN they commit THEN every id is distinct and the ids are gapless")
    void given_concurrentAppends_when_committed_should_mintDistinctGaplessIds() {
        PushProperties.Jdbc config = new PushProperties.Jdbc();
        config.setTable("push_event_lock_conc_test");
        config.setSweepInterval(Duration.ZERO);
        config.setTrimEvery(1000);
        JdbcPushStore store = new JdbcPushStore(JdbcTestDatabase.H2.dataSource("AppendLockTest"), config);
        store.afterPropertiesSet();
        try {
            List<Long> ids = Flux.fromStream(IntStream.range(0, 50).boxed())
                    .flatMap(i -> store.append(event(i), 100, Duration.ZERO), 16)
                    .map(e -> Long.parseLong(e.id()))
                    .collectList()
                    .block(Duration.ofSeconds(60));

            assertThat(ids).hasSize(50).doesNotHaveDuplicates();
            long min = ids.stream().mapToLong(Long::longValue).min().orElseThrow();
            long max = ids.stream().mapToLong(Long::longValue).max().orElseThrow();
            assertThat(max - min).isEqualTo(49);
        } finally {
            store.destroy();
        }
    }
}
