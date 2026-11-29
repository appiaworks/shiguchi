package dev.appiaworks.shiguchi.cursus.jdbc;

import dev.appiaworks.shiguchi.testing.postgres.TestPostgres;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;

@DisplayName("JdbcPushStoreExplicitId on Postgres over pgjdbc")
@Tag(TestPostgres.TAG)
class JdbcPushStoreExplicitIdPostgresTest extends JdbcPushStoreExplicitIdTest {

    @Override
    JdbcTestDatabase database() {
        return JdbcTestDatabase.POSTGRES;
    }
}
