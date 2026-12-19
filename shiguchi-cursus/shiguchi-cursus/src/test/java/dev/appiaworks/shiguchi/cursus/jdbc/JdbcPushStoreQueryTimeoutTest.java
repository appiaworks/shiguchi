package dev.appiaworks.shiguchi.cursus.jdbc;

import static org.assertj.core.api.Assertions.assertThat;

import dev.appiaworks.shiguchi.cursus.PushEvent;
import dev.appiaworks.shiguchi.cursus.PushProperties;
import dev.appiaworks.shiguchi.cursus.Topic;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import javax.sql.DataSource;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

@DisplayName("JDBC query timeout (H2)")
class JdbcPushStoreQueryTimeoutTest {

    /** A DataSource whose statements record the query timeout the code under test sets on them. */
    private static DataSource recording(DataSource target, List<Integer> timeouts) {
        return (DataSource) Proxy.newProxyInstance(
                DataSource.class.getClassLoader(), new Class<?>[] {DataSource.class}, (proxy, method, args) -> {
                    Object result = invoke(method, target, args);
                    if (!method.getName().equals("getConnection")) return result;
                    return Proxy.newProxyInstance(
                            Connection.class.getClassLoader(), new Class<?>[] {Connection.class}, (cp, cm, cargs) -> {
                                Object r = invoke(cm, result, cargs);
                                if (!cm.getName().equals("prepareStatement")
                                        && !cm.getName().equals("createStatement")) {
                                    return r;
                                }
                                Class<?> type = cm.getName().equals("prepareStatement")
                                        ? PreparedStatement.class
                                        : Statement.class;
                                return Proxy.newProxyInstance(
                                        type.getClassLoader(), new Class<?>[] {type}, (sp, sm, sargs) -> {
                                            if (sm.getName().equals("setQueryTimeout"))
                                                timeouts.add((Integer) sargs[0]);
                                            return invoke(sm, r, sargs);
                                        });
                            });
                });
    }

    private static Object invoke(Method method, Object target, Object[] args) throws Throwable {
        try {
            return method.invoke(target, args);
        } catch (InvocationTargetException e) {
            throw e.getCause();
        }
    }

    @Test
    @DisplayName(
            "GIVEN a 1500 ms query timeout WHEN the store and the broker run statements THEN each carries a 2 s limit")
    void given_queryTimeout_when_statementsRun_should_carryTheLimit() {
        List<Integer> timeouts = new CopyOnWriteArrayList<>();
        DataSource ds = recording(JdbcTestDatabase.H2.dataSource("JdbcPushStoreQueryTimeoutTest"), timeouts);
        PushProperties.Jdbc config = new PushProperties.Jdbc();
        config.setTable("push_event_timeout_test");
        config.setSweepInterval(Duration.ZERO);
        config.setQueryTimeout(Duration.ofMillis(1500));
        JdbcPushStore store = new JdbcPushStore(ds, config);
        store.afterPropertiesSet();
        JdbcPushBroker broker = new JdbcPushBroker(ds, config, null);
        try {
            PushEvent event = new PushEvent(Topic.parse("orders:1"), null, "{}".getBytes(), null, null, Instant.now());
            store.append(event, 10, Duration.ZERO).block(Duration.ofSeconds(20));
            timeouts.clear();

            store.range(Topic.parse("orders:1"), null, 10).collectList().block(Duration.ofSeconds(20));
            assertThat(timeouts).isNotEmpty().containsOnly(2);

            timeouts.clear();
            broker.start();
            assertThat(timeouts).isNotEmpty().containsOnly(2);
        } finally {
            broker.destroy();
            store.destroy();
        }
    }

    @Test
    @DisplayName("GIVEN sub-second, zero and null timeouts WHEN converted THEN they round up or mean no limit")
    void given_timeouts_when_converted_should_roundUpOrDisable() {
        assertThat(JdbcIo.queryTimeoutSeconds(Duration.ofMillis(1))).isEqualTo(1);
        assertThat(JdbcIo.queryTimeoutSeconds(Duration.ofMillis(1500))).isEqualTo(2);
        assertThat(JdbcIo.queryTimeoutSeconds(Duration.ofSeconds(60))).isEqualTo(60);
        assertThat(JdbcIo.queryTimeoutSeconds(Duration.ZERO)).isZero();
        assertThat(JdbcIo.queryTimeoutSeconds(null)).isZero();
    }
}
