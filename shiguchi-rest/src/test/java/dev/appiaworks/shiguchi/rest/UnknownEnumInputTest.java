package dev.appiaworks.shiguchi.rest;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.google.protobuf.DescriptorProtos.DescriptorProto;
import com.google.protobuf.DescriptorProtos.EnumDescriptorProto;
import com.google.protobuf.DescriptorProtos.EnumValueDescriptorProto;
import com.google.protobuf.DescriptorProtos.FieldDescriptorProto;
import com.google.protobuf.DescriptorProtos.FileDescriptorProto;
import com.google.protobuf.DescriptorProtos.MessageOptions;
import com.google.protobuf.Descriptors.Descriptor;
import com.google.protobuf.Descriptors.FileDescriptor;
import com.google.protobuf.DynamicMessage;
import com.google.protobuf.util.JsonFormat;
import dev.appiaworks.protobuf.extras.serde.ProtoJsonMapping;
import dev.appiaworks.shiguchi.config.ServiceDefinition;
import dev.appiaworks.shiguchi.grpc.GrpcDescriptorCache;
import dev.appiaworks.shiguchi.routing.ServiceEndpointContext;
import dev.appiaworks.shiguchi.serde.DynamicProtoSerde;
import dev.appiaworks.shiguchi.serde.DynamicSerializerFactory;
import dev.appiaworks.shiguchi.serde.SerdeSelector;
import dev.appiaworks.shiguchi.serde.StaticSerdeDetector;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/** Every request decoder refuses an unknown enum name and keeps an open enum's unknown number. */
@DisplayName("Unknown enum values in caller input, per decoder tier")
class UnknownEnumInputTest {

    private static Descriptor input;
    private static Descriptor closed;

    private final SerdeSelector serde =
            new SerdeSelector(new StaticSerdeDetector(), new DynamicProtoSerde(new GrpcDescriptorCache()));

    @BeforeAll
    static void buildDescriptors() throws Exception {
        input = file("proto3").findMessageTypeByName("Input");
        closed = file("proto2").findMessageTypeByName("Input");
    }

    @AfterEach
    void restoreDialect() {
        ProtoJsonMapping.install(ProtoJsonMapping.DEFAULTS);
    }

    private static FileDescriptor file(String syntax) throws Exception {
        EnumDescriptorProto scope = EnumDescriptorProto.newBuilder()
                .setName("Scope")
                .addValue(EnumValueDescriptorProto.newBuilder().setName("ALL").setNumber(0))
                .addValue(EnumValueDescriptorProto.newBuilder().setName("MINE").setNumber(1))
                .build();
        DescriptorProto.Builder message = DescriptorProto.newBuilder()
                .setName("Input")
                .addNestedType(DescriptorProto.newBuilder()
                        .setName("ByNameEntry")
                        .setOptions(MessageOptions.newBuilder().setMapEntry(true))
                        .addField(field("key", 1, FieldDescriptorProto.Type.TYPE_STRING))
                        .addField(field("value", 2, FieldDescriptorProto.Type.TYPE_ENUM)
                                .setTypeName(".e.Scope")))
                .addField(field("scope", 1, FieldDescriptorProto.Type.TYPE_ENUM).setTypeName(".e.Scope"))
                .addField(field("scopes", 2, FieldDescriptorProto.Type.TYPE_ENUM)
                        .setLabel(FieldDescriptorProto.Label.LABEL_REPEATED)
                        .setTypeName(".e.Scope"))
                .addField(field("by_name", 3, FieldDescriptorProto.Type.TYPE_MESSAGE)
                        .setLabel(FieldDescriptorProto.Label.LABEL_REPEATED)
                        .setTypeName(".e.Input.ByNameEntry"))
                .addField(field("child", 4, FieldDescriptorProto.Type.TYPE_MESSAGE)
                        .setTypeName(".e.Input"));
        return FileDescriptor.buildFrom(
                FileDescriptorProto.newBuilder()
                        .setName("enums-" + syntax + ".proto")
                        .setPackage("e")
                        .setSyntax(syntax)
                        .addEnumType(scope)
                        .addMessageType(message)
                        .build(),
                new FileDescriptor[0]);
    }

    private static FieldDescriptorProto.Builder field(String name, int number, FieldDescriptorProto.Type type) {
        return FieldDescriptorProto.newBuilder()
                .setName(name)
                .setNumber(number)
                .setType(type)
                .setLabel(FieldDescriptorProto.Label.LABEL_OPTIONAL);
    }

    private static ServiceEndpointContext context(boolean compiled) throws Exception {
        var ctx = new ServiceEndpointContext(new ServiceDefinition(), null);
        if (compiled) ctx.putSerializer(input, new DynamicSerializerFactory().compileDescriptor(input));
        ctx.setTypeRegistry(JsonFormat.TypeRegistry.getEmptyTypeRegistry());
        return ctx;
    }

    static Stream<Arguments> tiers() {
        return Stream.of(
                Arguments.of(false, false),
                Arguments.of(false, true),
                Arguments.of(true, false),
                Arguments.of(true, true));
    }

    private static void install(boolean strict) {
        ProtoJsonMapping.install(ProtoJsonMapping.DEFAULTS, List.of(), strict);
    }

    private static final List<String> UNKNOWN_NAMES = List.of(
            "{\"scope\":\"all\"}",
            "{\"scope\":\"1\"}",
            "{\"scopes\":[\"ALL\",\"nope\"]}",
            "{\"byName\":{\"k\":\"nope\"}}",
            "{\"child\":{\"child\":{\"scope\":\"nope\"}}}");

    private static final String UNKNOWN_NUMBERS =
            "{\"scope\":99,\"scopes\":[1,98],\"byName\":{\"k\":97},\"child\":{\"scope\":96}}";

    private static void assertRefused(Throwable thrown) {
        assertThat(thrown)
                .isInstanceOfSatisfying(
                        StatusRuntimeException.class,
                        e -> assertThat(e.getStatus().getCode()).isEqualTo(Status.Code.INVALID_ARGUMENT));
    }

    private static DynamicMessage expected(String json) throws Exception {
        DynamicMessage.Builder builder = DynamicMessage.newBuilder(input);
        JsonFormat.parser().merge(json, builder);
        return builder.build();
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> map(String json) throws Exception {
        return new GrpcRequestBuilder().buildRequestMap(input, Map.of(), Map.of(), json);
    }

    @ParameterizedTest(name = "compiled={0} strict={1}")
    @MethodSource("tiers")
    @DisplayName("GIVEN an unknown name WHEN the request map is bound SHOULD refuse it")
    void given_unknownName_when_boundFromMap_should_refuse(boolean compiled, boolean strict) throws Exception {
        install(strict);
        ServiceEndpointContext ctx = context(compiled);
        for (String json : UNKNOWN_NAMES) {
            Map<String, Object> fields = map(json);
            assertThatThrownBy(() -> ClientInput.toMessage(serde, fields, input, ctx))
                    .as(json)
                    .satisfies(UnknownEnumInputTest::assertRefused);
        }
    }

    @ParameterizedTest(name = "compiled={0} strict={1}")
    @MethodSource("tiers")
    @DisplayName("GIVEN unknown numbers on an open enum WHEN the request map is bound SHOULD keep them")
    void given_unknownNumber_when_boundFromMap_should_keepIt(boolean compiled, boolean strict) throws Exception {
        install(strict);

        DynamicMessage message = ClientInput.toMessage(serde, map(UNKNOWN_NUMBERS), input, context(compiled));

        assertThat(message).isEqualTo(expected(UNKNOWN_NUMBERS));
    }

    @ParameterizedTest(name = "compiled={0} strict={1}")
    @MethodSource("tiers")
    @DisplayName("GIVEN an unknown name WHEN JSON text is decoded SHOULD refuse it")
    void given_unknownName_when_decodedFromText_should_refuse(boolean compiled, boolean strict) throws Exception {
        install(strict);
        ServiceEndpointContext ctx = context(compiled);
        for (String json : UNKNOWN_NAMES) {
            assertThatThrownBy(() -> serde.deserialize(json, input, ctx, ctx.getTypeRegistry()))
                    .as(json)
                    .satisfies(UnknownEnumInputTest::assertRefused);
        }
    }

    @ParameterizedTest(name = "compiled={0} strict={1}")
    @MethodSource("tiers")
    @DisplayName("GIVEN unknown numbers on an open enum WHEN JSON text is decoded SHOULD keep them")
    void given_unknownNumber_when_decodedFromText_should_keepIt(boolean compiled, boolean strict) throws Exception {
        install(strict);
        ServiceEndpointContext ctx = context(compiled);

        DynamicMessage message = serde.deserialize(UNKNOWN_NUMBERS, input, ctx, ctx.getTypeRegistry());

        assertThat(message).isEqualTo(expected(UNKNOWN_NUMBERS));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("unknownForTheWire")
    @DisplayName("GIVEN an unknown name or number WHEN encoding straight to the wire SHOULD leave it to the map path")
    void given_unknownValue_when_encodedDirectly_should_bail(String body, Map<String, String> query) {
        assertThat(new DirectRequestEncoder(false).encode(input, Map.of(), query, body, "*"))
                .isNull();
    }

    static Stream<Arguments> unknownForTheWire() {
        return Stream.of(
                Arguments.of("{\"scope\":\"all\"}", Map.of()),
                Arguments.of("{\"scope\":\"1\"}", Map.of()),
                Arguments.of("{\"scope\":99}", Map.of()),
                Arguments.of("{\"byName\":{\"k\":\"nope\"}}", Map.of()),
                Arguments.of("{}", Map.of("scope", "1")),
                Arguments.of("{}", Map.of("scopes", "nope")));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("closedValues")
    @DisplayName("GIVEN a value a closed enum does not declare WHEN bound SHOULD refuse it")
    void given_unknownValueOfClosedEnum_when_bound_should_refuse(Object value) {
        assertThatThrownBy(() -> ClientInput.toMessage(serde, Map.of("scope", value), closed, context(false)))
                .satisfies(UnknownEnumInputTest::assertRefused);
    }

    static Stream<Object> closedValues() {
        return Stream.of("nope", 99);
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("caseInsensitive")
    @DisplayName("GIVEN case-insensitive enums WHEN a name differs only in case SHOULD bind it everywhere")
    void given_caseInsensitive_when_otherCase_should_bind(String body) throws Exception {
        var builder = new GrpcRequestBuilder(false, true);

        DynamicMessage message = ClientInput.toMessage(
                serde, builder.buildRequestMap(input, Map.of(), Map.of(), body), input, context(false));

        assertThat(message.toString()).contains("MINE");
    }

    static Stream<String> caseInsensitive() {
        return Stream.of(
                "{\"scope\":\"mine\"}",
                "{\"scopes\":[\"Mine\"]}",
                "{\"byName\":{\"k\":\"mine\"}}",
                "{\"child\":{\"byName\":{\"k\":\"mine\"}}}");
    }
}
