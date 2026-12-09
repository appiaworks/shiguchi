package dev.appiaworks.shiguchi.protobufjackson;

import static org.assertj.core.api.Assertions.assertThat;

import com.google.protobuf.Int64Value;
import com.google.type.Date;
import dev.appiaworks.protobuf.extras.ProtoJson;
import dev.appiaworks.shiguchi.autoconfigure.ShiguchiAutoConfiguration;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.jackson.autoconfigure.JacksonAutoConfiguration;
import org.springframework.boot.security.autoconfigure.ReactiveUserDetailsServiceAutoConfiguration;
import org.springframework.boot.security.autoconfigure.web.reactive.ReactiveWebSecurityAutoConfiguration;
import org.springframework.boot.test.context.runner.ReactiveWebApplicationContextRunner;
import org.springframework.cloud.gateway.route.InMemoryRouteDefinitionRepository;
import org.springframework.cloud.gateway.route.RouteDefinitionWriter;
import tools.jackson.databind.json.JsonMapper;

/** The starter next to the real gateway autoconfiguration: Jackson writes what the gateway's ProtoJson writes. */
class ProtobufJacksonInGatewayTest {

    private static final Date DAY =
            Date.newBuilder().setYear(2026).setMonth(9).setDay(22).build();

    private final ReactiveWebApplicationContextRunner runner = new ReactiveWebApplicationContextRunner()
            .withBean(MeterRegistry.class, SimpleMeterRegistry::new)
            .withBean(RouteDefinitionWriter.class, InMemoryRouteDefinitionRepository::new)
            .withConfiguration(AutoConfigurations.of(
                    ShiguchiAutoConfiguration.class,
                    ReactiveWebSecurityAutoConfiguration.class,
                    ReactiveUserDetailsServiceAutoConfiguration.class,
                    JacksonAutoConfiguration.class,
                    ProtobufJacksonAutoConfiguration.class));

    @Test
    @DisplayName("GIVEN the gateway, WHEN Jackson writes a message, SHOULD match the gateway's ProtoJson bean")
    void GIVEN_gateway_WHEN_jacksonWrites_SHOULD_matchGatewayProtoJson() {
        runner.run(context -> {
            assertThat(context).hasNotFailed();
            JsonMapper mapper = context.getBean(JsonMapper.class);
            assertThat(mapper.writeValueAsString(DAY))
                    .isEqualTo(context.getBean(ProtoJson.class).print(DAY));
            assertThat(mapper.writeValueAsString(DAY)).isEqualTo("\"2026-09-22\"");
        });
    }

    @Test
    @DisplayName("GIVEN shiguchi.json settings, WHEN Jackson writes and reads, SHOULD follow that dialect")
    void GIVEN_jsonSettings_WHEN_jacksonWritesAndReads_SHOULD_followDialect() {
        runner.withPropertyValues("shiguchi.json.scalar-types.date=false", "shiguchi.json.int64-as=NUMBER")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    JsonMapper mapper = context.getBean(JsonMapper.class);
                    assertThat(mapper.writeValueAsString(DAY)).isEqualTo("{\"year\":2026,\"month\":9,\"day\":22}");
                    assertThat(mapper.writeValueAsString(Int64Value.of(42))).isEqualTo("42");
                    assertThat(mapper.readValue("{\"year\":2026,\"month\":9,\"day\":22}", Date.class))
                            .isEqualTo(DAY);
                });
    }
}
