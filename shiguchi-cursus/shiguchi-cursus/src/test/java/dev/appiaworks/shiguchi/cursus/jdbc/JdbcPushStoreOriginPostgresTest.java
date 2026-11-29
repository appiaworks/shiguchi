package dev.appiaworks.shiguchi.cursus.jdbc;

import dev.appiaworks.shiguchi.testing.postgres.TestPostgres;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;

@DisplayName("JdbcPushStore origin attribute and session skip on Postgres over pgjdbc")
@Tag(TestPostgres.TAG)
class JdbcPushStoreOriginPostgresTest extends JdbcPushStoreOriginTest {

    @Override
    JdbcTestDatabase database() {
        return JdbcTestDatabase.POSTGRES;
    }
}
