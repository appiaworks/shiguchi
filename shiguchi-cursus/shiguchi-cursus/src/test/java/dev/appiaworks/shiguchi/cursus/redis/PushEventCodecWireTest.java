package dev.appiaworks.shiguchi.cursus.redis;

import static org.assertj.core.api.Assertions.assertThat;

import dev.appiaworks.shiguchi.cursus.PushEvent;
import dev.appiaworks.shiguchi.cursus.PushEventCodec;
import dev.appiaworks.shiguchi.cursus.Topic;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

@DisplayName("PushEventCodec wire format")
class PushEventCodecWireTest {

    private final Topic topic = Topic.parse("orders:123");

    @ParameterizedTest(name = "{0}")
    @ValueSource(
            strings = {
                "{\"price\":1.10}",
                "{\"n\":1e5}",
                "{\"n\":12345678901234567890.123456789}",
                "{ \"a\" : [ 1 , 2 ] }",
                "  {\"padded\":true}\n",
                "{\"s\":\"a\\u0041\\/b\"}",
                "{\"s\":\"}],\\\"data\\\":{\",\"t\":\"😀 é\"}",
                "[1.0,-0.0,1E+2]",
                "\"a \\\"quoted\\\" }, string\"",
                " 1.50 ",
                "-0",
                "true",
                "false ",
                "null",
                "\"😀\""
            })
    @DisplayName("GIVEN a payload WHEN it travels in the envelope SHOULD arrive byte for byte as published")
    void given_payload_when_encodedAndDecoded_should_keepItsBytes(String payload) {
        PushEvent event = new PushEvent(
                topic,
                "100-1",
                payload.getBytes(StandardCharsets.UTF_8),
                Map.of("user", "alice"),
                "k",
                Instant.ofEpochMilli(1705314645123L));

        PushEvent decoded = PushEventCodec.decode(PushEventCodec.encode(event));

        assertThat(new String(decoded.data(), StandardCharsets.UTF_8)).isEqualTo(payload);
        assertThat(decoded.attributes()).containsExactlyEntriesOf(Map.of("user", "alice"));
        assertThat(decoded.key()).isEqualTo("k");
        assertThat(decoded.time()).isEqualTo(Instant.ofEpochMilli(1705314645123L));
    }

    @Test
    @DisplayName("GIVEN a large payload WHEN it travels in the envelope SHOULD arrive byte for byte")
    void given_largePayload_when_encodedAndDecoded_should_keepItsBytes() {
        String payload = "{\"s\":\"" + "x😀".repeat(40_000) + "\",\"n\":1.10}";
        PushEvent event = new PushEvent(topic, "1", payload.getBytes(StandardCharsets.UTF_8), null, null, null);

        PushEvent decoded = PushEventCodec.decode(PushEventCodec.encode(event));

        assertThat(new String(decoded.data(), StandardCharsets.UTF_8)).isEqualTo(payload);
    }

    /** Literal envelopes as released instances write them: the format must not move under a rolling upgrade. */
    @Test
    @DisplayName("GIVEN envelopes written by earlier releases WHEN decoded SHOULD read every field")
    void given_oldEnvelopes_when_decoded_should_read() {
        String full = "{\"id\":\"100-1\",\"topic\":\"orders:123\",\"data\":{\"amount\":123.45},"
                + "\"attributes\":{\"user\":\"alice\"},\"key\":\"order:xyz\",\"time\":1705314645123,"
                + "\"typeUrl\":\"type.googleapis.com/acme.Order\",\"proto\":\"CgE3\"}";
        String bare = "{\"id\":\"7\",\"topic\":\"orders:123\",\"data\":null,\"time\":0}";

        PushEvent typed = PushEventCodec.decode(full);
        PushEvent tombstone = PushEventCodec.decode(bare);

        assertThat(typed.id()).isEqualTo("100-1");
        assertThat(typed.topic()).isEqualTo(topic);
        assertThat(new String(typed.data(), StandardCharsets.UTF_8)).isEqualTo("{\"amount\":123.45}");
        assertThat(typed.attributes()).containsExactlyEntriesOf(Map.of("user", "alice"));
        assertThat(typed.key()).isEqualTo("order:xyz");
        assertThat(typed.time()).isEqualTo(Instant.ofEpochMilli(1705314645123L));
        assertThat(typed.typeUrl()).isEqualTo("type.googleapis.com/acme.Order");
        assertThat(typed.proto()).containsExactly(10, 1, 55);
        assertThat(new String(tombstone.data(), StandardCharsets.UTF_8)).isEqualTo("null");
        assertThat(tombstone.attributes()).isEmpty();
        assertThat(tombstone.key()).isNull();
        assertThat(tombstone.typeUrl()).isNull();
        assertThat(PushEventCodec.encode(typed)).isEqualTo(full);
    }
}
