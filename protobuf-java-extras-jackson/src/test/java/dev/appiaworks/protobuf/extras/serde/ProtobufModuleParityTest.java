package dev.appiaworks.protobuf.extras.serde;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.google.protobuf.DynamicMessage;
import com.google.protobuf.Message;
import com.google.protobuf.Timestamp;
import com.google.type.Date;
import dev.appiaworks.protobuf.extras.ProtoJson;
import dev.appiaworks.protobuf.extras.jackson.ProtobufModule;
import dev.appiaworks.protobuf.extras.serde.typed.TypedParity;
import java.util.List;
import java.util.Map;
import java.util.Random;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.DatabindException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * The Jackson module is ProtoJson behind an ObjectMapper: for every message, the mapper must write
 * what ProtoJson writes and read what ProtoJson reads. Lives in the serde package to reuse the
 * random kitchen-sink messages of the core parity tests.
 */
class ProtobufModuleParityTest {

    private static final JsonMapper DEFAULT_MAPPER =
            JsonMapper.builder().addModule(new ProtobufModule()).build();

    private static final List<Long> SEEDS = List.of(1L, 2L, 3L, 5L, 8L, 13L, 21L, 34L, 55L, 89L, 144L, 233L);

    record Envelope(String id, TypedParity.AllTypes body, List<TypedParity.Inner> items, Map<String, Date> dates) {}

    private static JsonMapper mapperFor(ProtoJson json) {
        return JsonMapper.builder().addModule(new ProtobufModule(json)).build();
    }

    private static TypedParity.AllTypes random(long seed) throws Exception {
        return TypedWriterParityTest.randomAllTypes(new Random(seed));
    }

    @ParameterizedTest(name = "seed {0}")
    @ValueSource(longs = {1, 2, 3, 5, 8, 13, 21, 34, 55, 89, 144, 233})
    @DisplayName("GIVEN a random kitchen-sink message, WHEN the mapper writes it, SHOULD emit what ProtoJson prints")
    void GIVEN_randomMessage_WHEN_mapperWrites_SHOULD_matchProtoJson(long seed) throws Exception {
        TypedParity.AllTypes message = random(seed);

        String viaJackson = DEFAULT_MAPPER.writeValueAsString(message);
        String viaProtoJson = ProtoJson.defaults().print(message);

        assertThat(DEFAULT_MAPPER.readTree(viaJackson))
                .as("seed %d\njackson: %s\nprotojson: %s", seed, viaJackson, viaProtoJson)
                .isEqualTo(DEFAULT_MAPPER.readTree(viaProtoJson));
    }

    @ParameterizedTest(name = "seed {0}")
    @ValueSource(longs = {1, 2, 3, 5, 8, 13, 21, 34, 55, 89, 144, 233})
    @DisplayName(
            "GIVEN a random kitchen-sink message, WHEN the mapper reads its JSON, SHOULD build what ProtoJson parses")
    void GIVEN_randomMessageJson_WHEN_mapperReads_SHOULD_matchProtoJson(long seed) throws Exception {
        String json = ProtoJson.defaults().print(random(seed));

        TypedParity.AllTypes viaJackson = DEFAULT_MAPPER.readValue(json, TypedParity.AllTypes.class);
        TypedParity.AllTypes viaProtoJson = ProtoJson.defaults().parse(json, TypedParity.AllTypes.getDefaultInstance());

        assertThat(viaJackson).as("seed %d", seed).isEqualTo(viaProtoJson);
    }

    @ParameterizedTest(name = "seed {0}")
    @ValueSource(longs = {1, 2, 3, 5, 8})
    @DisplayName("GIVEN a custom dialect, WHEN the mapper writes and reads, SHOULD follow that dialect both ways")
    void GIVEN_customDialect_WHEN_roundTripped_SHOULD_followProtoJson(long seed) throws Exception {
        ProtoJson dialect = ProtoJson.builder()
                .int64AsNumber(true)
                .preserveProtoFieldNames(true)
                .enumsAsInts(true)
                .dateAsText(false)
                .build();
        JsonMapper mapper = mapperFor(dialect);
        TypedParity.AllTypes message = random(seed);

        String viaJackson = mapper.writeValueAsString(message);

        assertThat(mapper.readTree(viaJackson)).isEqualTo(mapper.readTree(dialect.print(message)));
        assertThat(mapper.readValue(viaJackson, TypedParity.AllTypes.class))
                .isEqualTo(dialect.parse(viaJackson, TypedParity.AllTypes.getDefaultInstance()));
    }

    @Test
    @DisplayName(
            "GIVEN messages as record components, list items and map values, WHEN round-tripped, SHOULD survive intact")
    void GIVEN_messagesInsideRecord_WHEN_roundTripped_SHOULD_surviveIntact() throws Exception {
        Envelope envelope = new Envelope(
                "e-1",
                TypedParity.AllTypes.newBuilder()
                        .setStr("hello")
                        .setI64(1L << 60)
                        .build(),
                List.of(TypedParity.Inner.newBuilder().setName("a").setRank(2).build()),
                Map.of(
                        "d",
                        Date.newBuilder().setYear(2026).setMonth(12).setDay(8).build()));

        String json = DEFAULT_MAPPER.writeValueAsString(envelope);
        Envelope back = DEFAULT_MAPPER.readValue(json, Envelope.class);

        assertThat(back).isEqualTo(envelope);
        JsonNode tree = DEFAULT_MAPPER.readTree(json);
        assertThat(tree.at("/body/i64").asString())
                .as("int64 is a string in the gateway dialect")
                .isEqualTo("1152921504606846976");
        assertThat(tree.at("/dates/d").asString())
                .as("google.type.Date is ISO text")
                .isEqualTo("2026-12-08");
    }

    @Test
    @DisplayName("GIVEN a Builder, WHEN the mapper writes it, SHOULD write the message it would build")
    void GIVEN_builder_WHEN_written_SHOULD_matchBuiltMessage() throws Exception {
        TypedParity.Inner.Builder builder =
                TypedParity.Inner.newBuilder().setName("b").setRank(7);

        assertThat(DEFAULT_MAPPER.readTree(DEFAULT_MAPPER.writeValueAsString(builder)))
                .isEqualTo(DEFAULT_MAPPER.readTree(DEFAULT_MAPPER.writeValueAsString(builder.build())));
    }

    @Test
    @DisplayName("GIVEN a DynamicMessage, WHEN the mapper writes it, SHOULD match the generated class's JSON")
    void GIVEN_dynamicMessage_WHEN_written_SHOULD_matchGenerated() throws Exception {
        TypedParity.AllTypes typed = random(7);
        DynamicMessage dynamic = DynamicMessage.parseFrom(typed.getDescriptorForType(), typed.toByteArray());

        assertThat(DEFAULT_MAPPER.readTree(DEFAULT_MAPPER.writeValueAsString(dynamic)))
                .isEqualTo(DEFAULT_MAPPER.readTree(DEFAULT_MAPPER.writeValueAsString(typed)));
    }

    @Test
    @DisplayName("GIVEN a single-value message, WHEN round-tripped at the top level, SHOULD be that value")
    void GIVEN_timestamp_WHEN_roundTripped_SHOULD_beIsoText() throws Exception {
        Timestamp ts = Timestamp.newBuilder()
                .setSeconds(1_700_000_000L)
                .setNanos(500_000_000)
                .build();

        String json = DEFAULT_MAPPER.writeValueAsString(ts);

        assertThat(json).isEqualTo("\"2023-11-14T22:13:20.500Z\"");
        assertThat(DEFAULT_MAPPER.readValue(json, Timestamp.class)).isEqualTo(ts);
    }

    @Test
    @DisplayName("GIVEN JSON null for a message property, WHEN read, SHOULD leave it null (Jackson's rule)")
    void GIVEN_jsonNull_WHEN_read_SHOULD_beNull() throws Exception {
        Envelope back = DEFAULT_MAPPER.readValue("{\"id\":\"x\",\"body\":null}", Envelope.class);

        assertThat(back.body()).isNull();
        assertThat(back.id()).isEqualTo("x");
    }

    @Test
    @DisplayName(
            "GIVEN a value that does not fit its field, WHEN read, SHOULD fail as a DatabindException carrying the proto reason")
    void GIVEN_badValue_WHEN_read_SHOULD_throwDatabindException() {
        assertThatThrownBy(() -> DEFAULT_MAPPER.readValue("{\"i32\":\"not a number\"}", TypedParity.AllTypes.class))
                .isInstanceOf(DatabindException.class)
                .hasMessageContaining("typedparity.AllTypes");
    }

    @Test
    @DisplayName("GIVEN a property declared as plain Message, WHEN read, SHOULD say it needs a generated class")
    void GIVEN_abstractMessageType_WHEN_read_SHOULD_explain() {
        assertThatThrownBy(() -> DEFAULT_MAPPER.readValue("{}", Message.class))
                .isInstanceOf(DatabindException.class)
                .hasMessageContaining("generated message class");
    }

    @Test
    @DisplayName(
            "GIVEN the module on the classpath, WHEN the mapper finds modules, SHOULD register it with the default dialect")
    void GIVEN_serviceLoader_WHEN_findAndAddModules_SHOULD_registerModule() throws Exception {
        JsonMapper mapper = JsonMapper.builder().findAndAddModules().build();

        assertThat(mapper.writeValueAsString(
                        Date.newBuilder().setYear(2026).setMonth(1).setDay(2).build()))
                .isEqualTo("\"2026-01-02\"");
    }

    @Test
    @DisplayName(
            "GIVEN a mapper without the module, WHEN a message is written, SHOULD NOT produce proto JSON (guards the opt-in)")
    void GIVEN_noModule_WHEN_written_SHOULD_notBeProtoJson() {
        JsonMapper plain = JsonMapper.builder().build();
        TypedParity.Inner inner = TypedParity.Inner.newBuilder().setName("x").build();

        assertThat(catchOutput(plain, inner)).isNotEqualTo(ProtoJson.defaults().print(inner));
    }

    private static String catchOutput(JsonMapper mapper, Object value) {
        try {
            return mapper.writeValueAsString(value);
        } catch (RuntimeException e) {
            return "failed: " + e.getClass().getSimpleName();
        }
    }
}
