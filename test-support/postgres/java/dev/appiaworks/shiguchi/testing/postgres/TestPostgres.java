package dev.appiaworks.shiguchi.testing.postgres;

import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;
import java.io.IOException;
import javax.sql.DataSource;
import org.postgresql.ds.PGSimpleDataSource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;

/**
 * One real Postgres per test JVM: embedded by default, a container when {@value #IMAGE_PROPERTY} names an image.
 *
 * <p>{@code test} runs every Postgres test on embedded Postgres (zonky), so the normal build needs no Docker.
 * {@code postgresIntegrationTest} sets {@value #IMAGE_PROPERTY} (the {@code postgresImage} Gradle property,
 * default in the root build) and runs the same classes, tagged {@value #TAG}, against the official image. The
 * server is shared: tests keep apart by using tables of their own. Connect through {@link #host()} and
 * {@link #port()} (or the URL helpers): a container's port is mapped, and its host is not always
 * {@code localhost}. The user, password and database are all {@code postgres}.
 *
 * <p>Shared by the modules listed in the root build's {@code postgresTestModules}, which add this directory to
 * their test sources; it is never published.
 */
public final class TestPostgres {

    /** The system property naming the image to run; embedded Postgres when it is unset or blank. */
    public static final String IMAGE_PROPERTY = "shiguchi.test.postgres.image";

    /** The JUnit tag of the classes {@code postgresIntegrationTest} runs. */
    public static final String TAG = "postgres";

    /** The user, its password and the database. */
    public static final String USER = "postgres";

    private static String host;
    private static int port;

    private TestPostgres() {}

    public static String host() {
        start();
        return host;
    }

    public static int port() {
        start();
        return port;
    }

    /** {@code jdbc:postgresql://host:port/postgres}. */
    public static String jdbcUrl() {
        return "jdbc:postgresql://" + host() + ":" + port() + "/" + USER;
    }

    /** {@code r2dbc:postgresql://host:port/postgres}, without credentials. */
    public static String r2dbcUrl() {
        return "r2dbc:postgresql://" + host() + ":" + port() + "/" + USER;
    }

    /** A pgjdbc {@link DataSource} on the {@code postgres} database, with the credentials set. */
    public static DataSource dataSource() {
        PGSimpleDataSource ds = new PGSimpleDataSource();
        ds.setUrl(jdbcUrl());
        ds.setUser(USER);
        ds.setPassword(USER);
        return ds;
    }

    private static synchronized void start() {
        if (host != null) {
            return;
        }
        String image = System.getProperty(IMAGE_PROPERTY, "").trim();
        if (image.isEmpty()) {
            EmbeddedPostgres postgres;
            try {
                postgres = EmbeddedPostgres.start();
            } catch (IOException e) {
                throw new IllegalStateException("cannot start embedded Postgres", e);
            }
            Runtime.getRuntime().addShutdownHook(new Thread(() -> {
                try {
                    postgres.close();
                } catch (IOException ignored) {
                    // shutting down
                }
            }));
            host = "localhost";
            port = postgres.getPort();
            return;
        }
        GenericContainer<?> container = new GenericContainer<>(image)
                .withEnv("POSTGRES_PASSWORD", USER)
                .withExposedPorts(5432)
                // The image logs it twice: once from the server that runs the init scripts, then for real.
                .waitingFor(Wait.forLogMessage(".*database system is ready to accept connections.*\\s", 2));
        container.start();
        // Stopped here as well as by Testcontainers' reaper, which local Podman setups often disable.
        Runtime.getRuntime().addShutdownHook(new Thread(container::stop));
        host = container.getHost();
        port = container.getMappedPort(5432);
    }
}
