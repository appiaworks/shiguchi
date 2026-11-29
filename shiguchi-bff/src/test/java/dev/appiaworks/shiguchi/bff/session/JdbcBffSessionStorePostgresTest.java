package dev.appiaworks.shiguchi.bff.session;

import dev.appiaworks.shiguchi.testing.postgres.TestPostgres;
import javax.sql.DataSource;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;

@DisplayName("JdbcBffSessionStore on Postgres over pgjdbc")
@Tag(TestPostgres.TAG)
class JdbcBffSessionStorePostgresTest extends JdbcBffSessionStoreTestBase {

    @Override
    DataSource newDataSource() {
        return TestPostgres.dataSource();
    }

    @Override
    String name() {
        return "pg";
    }
}
