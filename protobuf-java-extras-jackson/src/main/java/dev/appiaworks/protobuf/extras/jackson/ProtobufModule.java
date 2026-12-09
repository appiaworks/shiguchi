package dev.appiaworks.protobuf.extras.jackson;

import com.google.protobuf.Message;
import dev.appiaworks.protobuf.extras.ProtoJson;
import dev.appiaworks.protobuf.extras.api.ApiStatus;
import java.util.Objects;
import tools.jackson.core.Version;
import tools.jackson.databind.module.SimpleModule;

/**
 * Teaches an {@code ObjectMapper} to read and write protobuf messages in the JSON dialect of a
 * {@link ProtoJson}: the gateway's own by default, so a service that serialises with Jackson
 * produces what the gateway in front of it would, {@code google.type} messages as ISO text and
 * 64-bit integers as strings included.
 *
 * <pre>{@code
 * JsonMapper mapper = JsonMapper.builder()
 *         .addModule(new ProtobufModule())
 *         .build();
 *
 * String json = mapper.writeValueAsString(order);       // also as a field of a POJO or record
 * Order back  = mapper.readValue(json, Order.class);
 * }</pre>
 *
 * <p>Any message class, or builder, serialises; a generated class deserialises, and so does
 * {@code Message} or {@code DynamicMessage} when the property's declared type is the generated
 * class (Jackson needs a concrete type to build). The work is {@link ProtoJson}'s, so the compiled
 * tiers speed Jackson up too. An instance is immutable; {@code findAndAddModules()} registers one
 * with the defaults.
 */
@ApiStatus(value = ApiStatus.Status.EXPERIMENTAL, since = "1.1.0")
public final class ProtobufModule extends SimpleModule {

    private static final long serialVersionUID = 1L;

    private final transient ProtoJson json;

    /** A module speaking {@link ProtoJson#defaults()}: the gateway's dialect. */
    public ProtobufModule() {
        this(ProtoJson.defaults());
    }

    /** A module speaking the dialect of {@code json}, your scalar codecs and print options included. */
    public ProtobufModule(ProtoJson json) {
        super("ProtobufModule", Version.unknownVersion());
        this.json = Objects.requireNonNull(json, "json");
    }

    /** The serde this module reads and writes through. */
    public ProtoJson protoJson() {
        return json;
    }

    @Override
    public Object getRegistrationId() {
        // One module per mapper: a second registration (another dialect) must not be dropped as a duplicate
        // of the first, so the id carries the instance.
        return getClass().getName() + "@" + System.identityHashCode(json);
    }

    @Override
    public void setupModule(SetupContext context) {
        super.setupModule(context);
        context.addSerializers(new ProtobufSerializers(json));
        context.addDeserializers(new ProtobufDeserializers(json));
    }

    /** Whether Jackson should hand this type to the module. */
    static boolean handles(Class<?> type) {
        return Message.class.isAssignableFrom(type);
    }
}
