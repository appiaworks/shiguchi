package dev.appiaworks.shiguchi.cursus.postgres;

import io.r2dbc.spi.Connection;
import io.r2dbc.spi.ConnectionFactory;
import io.r2dbc.spi.ConnectionFactoryMetadata;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.time.Duration;
import org.reactivestreams.Publisher;
import org.springframework.r2dbc.core.DatabaseClient;
import reactor.core.publisher.Mono;

/**
 * A server-side time limit for the statements of the Postgres engine.
 *
 * <p>R2DBC has no per-statement timeout, only {@link Connection#setStatementTimeout}, which the
 * Postgres driver implements as the session's {@code statement_timeout}. The engine's own
 * {@link DatabaseClient} therefore gets a {@link ConnectionFactory} that sets the limit on every
 * connection it hands out and clears it again when the connection is released, so a connection
 * pool the application shares is never left with the limit set. That is two extra round trips per
 * operation; with a limit of zero nothing is wrapped and nothing is paid. A statement over the
 * limit fails with the driver's {@code canceling statement due to statement timeout}.
 */
public final class StatementTimeouts {

    private StatementTimeouts() {}

    /**
     * The client to run the engine's statements on.
     *
     * @param client the application's client
     * @param timeout the limit; zero or negative leaves {@code client} untouched
     * @return {@code client}, or a plain client over the same connection factory that limits every statement to {@code timeout}
     */
    public static DatabaseClient limit(DatabaseClient client, Duration timeout) {
        if (timeout == null || timeout.isZero() || timeout.isNegative()) return client;
        return DatabaseClient.builder()
                .connectionFactory(wrap(client.getConnectionFactory(), timeout))
                .build();
    }

    static ConnectionFactory wrap(ConnectionFactory delegate, Duration timeout) {
        return new ConnectionFactory() {
            @Override
            public Publisher<? extends Connection> create() {
                return Mono.from(delegate.create())
                        .flatMap(connection -> Mono.from(connection.setStatementTimeout(timeout))
                                .then(Mono.just(limited(connection))));
            }

            @Override
            public ConnectionFactoryMetadata getMetadata() {
                return delegate.getMetadata();
            }
        };
    }

    /** The connection, clearing the limit before it is closed or returned to a pool. */
    private static Connection limited(Connection connection) {
        return (Connection) Proxy.newProxyInstance(
                Connection.class.getClassLoader(), new Class<?>[] {Connection.class}, (proxy, method, args) -> {
                    if (method.getName().equals("close") && method.getParameterCount() == 0) {
                        return Mono.from(connection.setStatementTimeout(Duration.ZERO))
                                .onErrorResume(e -> Mono.empty())
                                .then(Mono.from(connection.close()));
                    }
                    try {
                        return method.invoke(connection, args);
                    } catch (InvocationTargetException e) {
                        throw e.getCause();
                    }
                });
    }
}
