package dev.appiaworks.shiguchi.cursus.jdbc;

import dev.appiaworks.shiguchi.testing.postgres.TestPostgres;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;

@DisplayName("JdbcPushStore KEY ordering and seek on Postgres over pgjdbc")
@Tag(TestPostgres.TAG)
class JdbcPushStoreOrderingPostgresTest extends JdbcPushStoreOrderingTest {

    @Override
    JdbcTestDatabase database() {
        return JdbcTestDatabase.POSTGRES;
    }
}
