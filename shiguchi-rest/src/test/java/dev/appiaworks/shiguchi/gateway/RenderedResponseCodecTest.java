package dev.appiaworks.shiguchi.gateway;

import static org.assertj.core.api.Assertions.assertThat;

import dev.appiaworks.shiguchi.config.RestConfig;
import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.zip.GZIPInputStream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.util.unit.DataSize;

@DisplayName("RenderedResponseCodec")
class RenderedResponseCodecTest {

    private static RenderedResponse response(MediaType type, String body) {
        HttpHeaders headers = new HttpHeaders();
        headers.add("X-Version", "7");
        headers.add("X-Version", "8");
        return new RenderedResponse(type, headers, body.getBytes(StandardCharsets.UTF_8), "\"res\"");
    }

    private static RestConfig compressing(long minSize) {
        RestConfig rest = new RestConfig();
        rest.getCompression().setEnabled(true);
        rest.getCompression().setMinSize(DataSize.ofBytes(minSize));
        return rest;
    }

    @Test
    @DisplayName("GIVEN a compressible answer WHEN round-tripped SHOULD bring back its tag and gzipped body")
    void GIVEN_a_compressible_answer_WHEN_round_tripped_SHOULD_bring_back_its_tag_and_gzipped_body() throws Exception {
        RenderedResponseCodec codec = ResponseCache.codec(compressing(0));
        RenderedResponse fresh = response(MediaType.APPLICATION_JSON, "{\"name\":\"a book\"}");

        RenderedResponse decoded = codec.decode(codec.encode(fresh));

        assertThat(decoded.gzippedIfComputed()).as("stored, not recomputed").isNotNull();
        try (GZIPInputStream gzip = new GZIPInputStream(new ByteArrayInputStream(decoded.gzippedIfComputed()))) {
            assertThat(gzip.readAllBytes()).isEqualTo(fresh.body());
        }
        assertThat(decoded.hashTag())
                .isEqualTo(response(MediaType.APPLICATION_JSON, "{\"name\":\"a book\"}")
                        .hashTag());
        assertThat(decoded.body()).isEqualTo(fresh.body());
        assertThat(decoded.contentType()).isEqualTo(MediaType.APPLICATION_JSON);
        assertThat(decoded.headers().get("X-Version")).containsExactly("7", "8");
        assertThat(decoded.resourceEtag()).isEqualTo("\"res\"");
        assertThat(codec.version()).isEqualTo(2);
    }

    @Test
    @DisplayName("GIVEN an answer compression skips WHEN round-tripped SHOULD store no gzipped body")
    void GIVEN_an_answer_compression_skips_WHEN_round_tripped_SHOULD_store_no_gzipped_body() {
        RenderedResponse small = response(MediaType.APPLICATION_JSON, "{}");
        RenderedResponse image = response(MediaType.IMAGE_PNG, "x".repeat(4096));

        RenderedResponseCodec codec = ResponseCache.codec(compressing(1024));

        assertThat(codec.decode(codec.encode(small)).gzippedIfComputed())
                .as("below min-size")
                .isNull();
        assertThat(codec.decode(codec.encode(image)).gzippedIfComputed())
                .as("not a compressed mime type")
                .isNull();
        assertThat(ResponseCache.codec(new RestConfig())
                        .decode(ResponseCache.codec(new RestConfig()).encode(small))
                        .hashTag())
                .as("compression off still stores the tag")
                .isEqualTo(small.hashTag());
    }
}
