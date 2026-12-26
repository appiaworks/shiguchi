package dev.appiaworks.protobuf.extras.serde;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.google.protobuf.StringValue;
import com.google.type.PostalAddress;
import java.math.BigDecimal;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** Scalars at the edges of {@link StrictScalars} and {@link ExactScalars}. */
class ScalarInputLimitsTest {

    private static final com.google.protobuf.Descriptors.FieldDescriptor REVISION =
            PostalAddress.getDescriptor().findFieldByName("revision");

    @ParameterizedTest
    @ValueSource(strings = {"1e-999999999", "-12e-2000000000", "1e999999999", "0.5"})
    @DisplayName("GIVEN a number that is not whole or not in range WHEN read as an integer SHOULD refuse it at once")
    void GIVEN_hugeExponent_WHEN_readAsInteger_SHOULD_refuseWithoutExpanding(String text) {
        Assertions.assertTimeoutPreemptively(Duration.ofSeconds(5), () -> {
            assertThatThrownBy(() -> StrictScalars.fieldValue(REVISION, text)).isInstanceOf(RuntimeException.class);
            assertThatThrownBy(() -> StrictScalars.fieldValue(REVISION, new BigDecimal(text)))
                    .isInstanceOf(RuntimeException.class);
        });
    }

    @ParameterizedTest
    @ValueSource(strings = {"0e-999999999", "0e999999999", "0.000"})
    @DisplayName("GIVEN a zero of any scale WHEN read as an integer SHOULD be 0")
    void GIVEN_scaledZero_WHEN_readAsInteger_SHOULD_beZero(String text) {
        Assertions.assertTimeoutPreemptively(
                Duration.ofSeconds(5),
                () -> assertThat(StrictScalars.fieldValue(REVISION, text)).isEqualTo(0));
    }

    @Test
    @DisplayName(
            "GIVEN whole numbers with a fraction part or exponent WHEN read as an integer SHOULD keep proto3's value")
    void GIVEN_wholeDecimal_WHEN_readAsInteger_SHOULD_accept() {
        assertThat(StrictScalars.fieldValue(REVISION, "100.00")).isEqualTo(100);
        assertThat(StrictScalars.fieldValue(REVISION, "1e2")).isEqualTo(100);
        assertThat(StrictScalars.fieldValue(REVISION, "1200e-2")).isEqualTo(12);
    }

    @Test
    @DisplayName("GIVEN text WHEN checked SHOULD refuse half a surrogate pair only")
    void GIVEN_text_WHEN_checked_SHOULD_refuseLoneSurrogates() {
        for (String ok : List.of("", "abc", "\ud83d\ude00", "a\ud83d\ude00\ud83d\ude00b")) {
            assertThat(ExactScalars.find(ok, StringValue.getDescriptor()))
                    .as(ok)
                    .isNull();
        }
        for (String lone : List.of("\ud800", "a\udc00", "\ud800a", "\ud800\ud83d\ude00", "\ude00\ud83d")) {
            assertThat(ExactScalars.find(lone, StringValue.getDescriptor())).isNotNull();
        }
    }
}
