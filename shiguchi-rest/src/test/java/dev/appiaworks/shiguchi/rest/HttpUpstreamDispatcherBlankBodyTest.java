package dev.appiaworks.shiguchi.rest;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

@DisplayName("HttpUpstreamDispatcher: blank response body")
class HttpUpstreamDispatcherBlankBodyTest {

    @ParameterizedTest
    @ValueSource(strings = {"", " ", "\r\n\t", "\u001c\u001f", "  ", " ", " é", "{}", "  []", "\u0000", "a "})
    @DisplayName("the byte check agrees with String.isBlank")
    void GIVEN_aBody_WHEN_checkedAsBytes_SHOULD_agreeWithStringIsBlank(String body) {
        assertThat(HttpUpstreamDispatcher.isBlank(body.getBytes(StandardCharsets.UTF_8)))
                .isEqualTo(body.isBlank());
    }
}
