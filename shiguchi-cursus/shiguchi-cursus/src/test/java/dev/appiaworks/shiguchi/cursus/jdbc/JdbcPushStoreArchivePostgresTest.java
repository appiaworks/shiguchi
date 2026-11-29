package dev.appiaworks.shiguchi.cursus.jdbc;

import dev.appiaworks.shiguchi.testing.postgres.TestPostgres;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;

@DisplayName("JdbcPushStoreArchive on Postgres over pgjdbc")
@Tag(TestPostgres.TAG)
class JdbcPushStoreArchivePostgresTest extends JdbcPushStoreArchiveTest {

    @Override
    JdbcTestDatabase database() {
        return JdbcTestDatabase.POSTGRES;
    }
}
