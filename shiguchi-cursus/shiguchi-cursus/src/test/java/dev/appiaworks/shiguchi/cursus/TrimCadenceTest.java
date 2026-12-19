package dev.appiaworks.shiguchi.cursus;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

@DisplayName("TrimCadence (bounded striped append counters)")
class TrimCadenceTest {

    @Test
    @DisplayName("GIVEN one topic and every=4 WHEN appending SHOULD be due on every 4th append")
    void given_oneTopic_when_appending_should_beDueEveryNth() {
        TrimCadence cadence = new TrimCadence();
        Topic topic = Topic.parse("orders:1");
        int due = 0;
        for (int i = 1; i <= 12; i++) {
            boolean d = cadence.due(topic, 4);
            if (d) due++;
            assertThat(d).isEqualTo(i % 4 == 0);
        }
        assertThat(due).isEqualTo(3);
    }

    @Test
    @DisplayName("GIVEN every=1 WHEN appending to any topic SHOULD always be due")
    void given_everyOne_when_appending_should_alwaysBeDue() {
        TrimCadence cadence = new TrimCadence();
        for (int i = 0; i < 1000; i++)
            assertThat(cadence.due(Topic.parse("user:" + i), 1)).isTrue();
    }

    @Test
    @DisplayName("GIVEN a million distinct topics WHEN appending SHOULD keep the same fixed number of counters")
    void given_manyTopics_when_appending_should_stayBounded() {
        TrimCadence cadence = new TrimCadence();
        int due = 0;
        for (int i = 0; i < 1_000_000; i++) if (cadence.due(Topic.parse("user:" + i), 16)) due++;
        // One counter per stripe, whatever the topic count: roughly one trim per 16 appends overall.
        assertThat(due).isBetween(1_000_000 / 16 - TrimCadence.STRIPES, 1_000_000 / 16);
    }
}
