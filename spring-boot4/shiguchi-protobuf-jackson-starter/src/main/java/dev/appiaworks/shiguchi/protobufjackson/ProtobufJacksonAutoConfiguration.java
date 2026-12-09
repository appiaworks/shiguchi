package dev.appiaworks.shiguchi.protobufjackson;

import dev.appiaworks.protobuf.extras.ProtoJson;
import dev.appiaworks.protobuf.extras.jackson.ProtobufModule;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.context.annotation.Bean;
import tools.jackson.databind.json.JsonMapper;

/**
 * Registers {@link ProtobufModule} so Boot's {@code JsonMapper} reads and writes proto messages with
 * {@link ProtoJson}. The module uses the application's {@link ProtoJson} bean: inside a gateway that
 * is the gateway's own dialect ({@code shiguchi.json.*}), so a controller returning a message writes
 * what the REST surface writes. Without such a bean it uses {@link ProtoJson#defaults()}. Define your
 * own {@link ProtobufModule} bean to replace this one.
 */
@AutoConfiguration(
        afterName = "dev.appiaworks.shiguchi.autoconfigure.ShiguchiAutoConfiguration",
        beforeName = "org.springframework.boot.jackson.autoconfigure.JacksonAutoConfiguration")
@ConditionalOnClass({JsonMapper.class, ProtobufModule.class})
public class ProtobufJacksonAutoConfiguration {

    @Bean
    @ConditionalOnMissingBean(ProtobufModule.class)
    public ProtobufModule protobufModule(ObjectProvider<ProtoJson> json) {
        return new ProtobufModule(json.getIfAvailable(ProtoJson::defaults));
    }
}
