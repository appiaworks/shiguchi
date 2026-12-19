package dev.appiaworks.shiguchi.cursus.postgres;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.appiaworks.shiguchi.testing.postgres.TestPostgres;
import java.time.Duration;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.r2dbc.core.DatabaseClient;

@DisplayName("StatementTimeouts: the Postgres engine's server-side statement limit")
@Tag(TestPostgres.TAG)
class StatementTimeoutsTest {

    @Test
    @DisplayName("GIVEN a zero timeout WHEN limiting a client SHOULD return that same client untouched")
    void given_zero_timeout_when_limited_should_return_same_client() {
        DatabaseClient client = EmbeddedPg.client();

        assertThat(StatementTimeouts.limit(client, Duration.ZERO)).isSameAs(client);
    }

    @Test
    @DisplayName("GIVEN a 300 ms limit WHEN a statement runs for 3 s SHOULD be cancelled by the server")
    void given_limit_when_statement_runs_longer_should_be_cancelled() {
        DatabaseClient limited = StatementTimeouts.limit(EmbeddedPg.client(), Duration.ofMillis(300));

        assertThatThrownBy(() ->
                        limited.sql("SELECT pg_sleep(3)").fetch().rowsUpdated().block(Duration.ofSeconds(20)))
                .hasMessageContaining("statement timeout");
    }

    @Test
    @DisplayName("GIVEN a 5 s limit WHEN a quick statement runs SHOULD complete normally")
    void given_limit_when_statement_is_quick_should_complete() {
        DatabaseClient limited = StatementTimeouts.limit(EmbeddedPg.client(), Duration.ofSeconds(5));

        Long one = limited.sql("SELECT 1 AS n")
                .map(row -> row.get("n", Long.class))
                .one()
                .block(Duration.ofSeconds(20));

        assertThat(one).isEqualTo(1L);
    }

    @Test
    @DisplayName("GIVEN no limit WHEN a statement sleeps 1 s SHOULD finish, so the limit comes only from the option")
    void given_no_limit_when_statement_sleeps_should_finish() {
        DatabaseClient plain = EmbeddedPg.client();

        assertThat(plain.sql("SELECT pg_sleep(1)").fetch().rowsUpdated().block(Duration.ofSeconds(20)))
                .isNotNull();
    }
}
