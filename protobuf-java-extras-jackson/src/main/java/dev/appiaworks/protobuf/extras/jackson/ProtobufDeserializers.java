package dev.appiaworks.protobuf.extras.jackson;

import com.google.protobuf.Message;
import dev.appiaworks.protobuf.extras.ProtoJson;
import dev.appiaworks.protobuf.extras.ProtoJsonException;
import java.lang.reflect.Method;
import java.util.concurrent.ConcurrentHashMap;
import tools.jackson.core.JsonParser;
import tools.jackson.databind.BeanDescription;
import tools.jackson.databind.DatabindException;
import tools.jackson.databind.DeserializationConfig;
import tools.jackson.databind.DeserializationContext;
import tools.jackson.databind.JavaType;
import tools.jackson.databind.ValueDeserializer;
import tools.jackson.databind.deser.Deserializers;

/** Finds {@link MessageDeserializer} for generated message classes. */
final class ProtobufDeserializers extends Deserializers.Base {

    private final ProtoJson json;
    private final ConcurrentHashMap<Class<?>, Message> prototypes = new ConcurrentHashMap<>();

    ProtobufDeserializers(ProtoJson json) {
        this.json = json;
    }

    @Override
    public ValueDeserializer<?> findBeanDeserializer(
            JavaType type, DeserializationConfig config, BeanDescription.Supplier beanDesc) {
        Class<?> raw = type.getRawClass();
        if (!ProtobufModule.handles(raw)) return null;
        // Message and DynamicMessage have no default instance: the property must name a generated class.
        return new MessageDeserializer(raw, json, prototypes);
    }

    @Override
    public boolean hasDeserializerFor(DeserializationConfig config, Class<?> valueType) {
        return ProtobufModule.handles(valueType);
    }

    private static final class MessageDeserializer extends ValueDeserializer<Message> {

        private final Class<?> type;
        private final ProtoJson json;
        private final ConcurrentHashMap<Class<?>, Message> prototypes;

        MessageDeserializer(Class<?> type, ProtoJson json, ConcurrentHashMap<Class<?>, Message> prototypes) {
            this.type = type;
            this.json = json;
            this.prototypes = prototypes;
        }

        @Override
        public Message deserialize(JsonParser p, DeserializationContext ctxt) {
            Message prototype = prototypes.get(type);
            if (prototype == null) {
                prototype = defaultInstance(ctxt);
                prototypes.put(type, prototype);
            }
            try {
                return json.parse(p, prototype);
            } catch (ProtoJsonException e) {
                // Jackson callers handle DatabindException; the proto detail stays in the message and cause.
                throw DatabindException.from(p, e.getMessage(), e);
            }
        }

        @Override
        public Class<?> handledType() {
            return type;
        }

        private Message defaultInstance(DeserializationContext ctxt) {
            try {
                Method method = type.getMethod("getDefaultInstance");
                return (Message) method.invoke(null);
            } catch (ReflectiveOperationException | ClassCastException e) {
                throw DatabindException.from(
                        ctxt.getParser(),
                        "Cannot read " + type.getName() + " from JSON: it has no getDefaultInstance(); "
                                + "declare the property as the generated message class");
            }
        }
    }
}
