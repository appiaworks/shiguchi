package dev.appiaworks.shiguchi.graphql;

import static org.assertj.core.api.Assertions.assertThat;

import graphql.ExecutionResult;
import graphql.ExecutionResultImpl;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class ResultSizeTest {

    private static ExecutionResult result(Object data) {
        return ExecutionResultImpl.newExecutionResult().data(data).build();
    }

    /** The size of {@code data} alone: absent extensions count 4. */
    private static long size(Object data) {
        return ResultSize.of(result(data), Long.MAX_VALUE) - 4;
    }

    @Test
    @DisplayName("GIVEN JSON shaped values WHEN sized SHOULD count their approximate characters")
    void GIVEN_json_values_WHEN_sized_SHOULD_count_characters() {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("a", "xyz"); // 1 + 4 + 5
        data.put("b", List.of(1, true)); // 1 + 4 + 2 + 9 + 5
        data.put("c", null); // 1 + 4 + 4

        assertThat(size(data)).isEqualTo(2 + 10 + 21 + 9);
        assertThat(size(Set.of("ab"))).isEqualTo(2 + 5);
        assertThat(size(new Object[] {"ab"})).isEqualTo(2 + 5);
    }

    @Test
    @DisplayName("GIVEN a value of an unknown type WHEN sized SHOULD count a flat size without rendering it")
    void GIVEN_unknown_type_WHEN_sized_SHOULD_not_render_it() {
        Object opaque = new Object() {
            @Override
            public String toString() {
                throw new AssertionError("rendered");
            }
        };

        assertThat(size(opaque)).isEqualTo(ResultSize.UNKNOWN);
        assertThat(size(Map.of(opaque, "a"))).isEqualTo(2 + ResultSize.UNKNOWN + 4 + 3);
    }

    @Test
    @DisplayName("GIVEN a result over the limit WHEN sized SHOULD stop walking it")
    void GIVEN_over_limit_WHEN_sized_SHOULD_stop() {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("a", "x".repeat(100));
        data.put("b", "x".repeat(100));
        data.put("c", List.of("x".repeat(100)));

        assertThat(ResultSize.of(result(data), 50)).isBetween(51L, 120L);
    }
}
