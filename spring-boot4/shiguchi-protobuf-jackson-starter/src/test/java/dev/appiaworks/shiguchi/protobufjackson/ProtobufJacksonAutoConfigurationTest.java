package dev.appiaworks.shiguchi.protobufjackson;

import static org.assertj.core.api.Assertions.assertThat;

import com.google.protobuf.Duration;
import dev.appiaworks.protobuf.extras.ProtoJson;
import dev.appiaworks.protobuf.extras.jackson.ProtobufModule;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.jackson.autoconfigure.JacksonAutoConfiguration;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import tools.jackson.databind.json.JsonMapper;

class ProtobufJacksonAutoConfigurationTest {

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withConfiguration(
                    AutoConfigurations.of(JacksonAutoConfiguration.class, ProtobufJacksonAutoConfiguration.class));

    @Test
    @DisplayName("GIVEN no ProtoJson bean, WHEN the context starts, SHOULD write protos with the default dialect")
    void GIVEN_noProtoJsonBean_WHEN_started_SHOULD_useDefaults() {
        runner.run(context -> {
            assertThat(context).hasSingleBean(ProtobufModule.class);
            String json = context.getBean(JsonMapper.class)
                    .writeValueAsString(Duration.newBuilder().setSeconds(3).build());
            assertThat(json).isEqualTo("\"3s\"");
        });
    }

    @Test
    @DisplayName("GIVEN a ProtoJson bean, WHEN the context starts, SHOULD write protos in that dialect")
    void GIVEN_protoJsonBean_WHEN_started_SHOULD_useItsDialect() {
        runner.withBean(
                        ProtoJson.class,
                        () -> ProtoJson.builder()
                                .durationFormat(ProtoJson.DurationFormat.ISO_8601)
                                .build())
                .run(context -> {
                    String json = context.getBean(JsonMapper.class)
                            .writeValueAsString(
                                    Duration.newBuilder().setSeconds(3).build());
                    assertThat(json).isEqualTo("\"PT3S\"");
                });
    }

    @Test
    @DisplayName("GIVEN a user ProtobufModule bean, WHEN the context starts, SHOULD back off")
    void GIVEN_userModule_WHEN_started_SHOULD_backOff() {
        ProtobufModule mine = new ProtobufModule();
        runner.withBean(ProtobufModule.class, () -> mine).run(context -> {
            assertThat(context).hasSingleBean(ProtobufModule.class);
            assertThat(context.getBean(ProtobufModule.class)).isSameAs(mine);
        });
    }

    @Test
    @DisplayName("GIVEN the module is absent, WHEN the context starts, SHOULD register nothing")
    void GIVEN_noModuleOnClasspath_WHEN_started_SHOULD_registerNothing() {
        runner.withClassLoader(new org.springframework.boot.test.context.FilteredClassLoader(ProtobufModule.class))
                .run(context -> assertThat(context).doesNotHaveBean("protobufModule"));
    }
}
