package dev.appiaworks.protobuf.extras.jackson;

import com.fasterxml.jackson.annotation.JsonFormat;
import com.google.protobuf.Message;
import com.google.protobuf.MessageOrBuilder;
import dev.appiaworks.protobuf.extras.ProtoJson;
import tools.jackson.core.JsonGenerator;
import tools.jackson.databind.BeanDescription;
import tools.jackson.databind.JavaType;
import tools.jackson.databind.SerializationConfig;
import tools.jackson.databind.SerializationContext;
import tools.jackson.databind.ValueSerializer;
import tools.jackson.databind.ser.Serializers;

/** Finds {@link MessageSerializer} for message and builder classes. */
final class ProtobufSerializers extends Serializers.Base {

    private final ValueSerializer<MessageOrBuilder> serializer;

    ProtobufSerializers(ProtoJson json) {
        this.serializer = new MessageSerializer(json);
    }

    @Override
    public ValueSerializer<?> findSerializer(
            SerializationConfig config,
            JavaType type,
            BeanDescription.Supplier beanDesc,
            JsonFormat.Value formatOverrides) {
        Class<?> raw = type.getRawClass();
        return MessageOrBuilder.class.isAssignableFrom(raw) ? serializer : null;
    }

    private static final class MessageSerializer extends ValueSerializer<MessageOrBuilder> {

        private final ProtoJson json;

        MessageSerializer(ProtoJson json) {
            this.json = json;
        }

        @Override
        public void serialize(MessageOrBuilder value, JsonGenerator gen, SerializationContext ctxt) {
            Message message = value instanceof Message m ? m : ((Message.Builder) value).buildPartial();
            json.write(message, gen);
        }

        @Override
        public Class<?> handledType() {
            return MessageOrBuilder.class;
        }
    }
}
