package dev.appiaworks.shiguchi.cursus.postgres;

import dev.appiaworks.shiguchi.testing.postgres.TestPostgres;
import io.r2dbc.spi.ConnectionFactories;
import io.r2dbc.spi.ConnectionFactory;
import org.springframework.r2dbc.core.DatabaseClient;

/** R2DBC access to the {@link TestPostgres} the Postgres engine tests share (each uses its own tables). */
public final class EmbeddedPg {

    private EmbeddedPg() {}

    static ConnectionFactory connectionFactory() {
        return ConnectionFactories.get("r2dbc:postgresql://" + TestPostgres.USER + ":" + TestPostgres.USER + "@"
                + TestPostgres.host() + ":" + TestPostgres.port() + "/" + TestPostgres.USER);
    }

    static DatabaseClient client() {
        return DatabaseClient.create(connectionFactory());
    }
}
