package dev.appiaworks.shiguchi.serde;

import static org.assertj.core.api.Assertions.assertThat;

import com.google.protobuf.DescriptorProtos.DescriptorProto;
import com.google.protobuf.DescriptorProtos.EnumDescriptorProto;
import com.google.protobuf.DescriptorProtos.EnumValueDescriptorProto;
import com.google.protobuf.DescriptorProtos.FieldDescriptorProto;
import com.google.protobuf.DescriptorProtos.FileDescriptorProto;
import com.google.protobuf.DescriptorProtos.MessageOptions;
import com.google.protobuf.Descriptors.Descriptor;
import com.google.protobuf.Descriptors.FileDescriptor;
import com.google.protobuf.DynamicMessage;
import com.google.protobuf.WrappersProto;
import dev.appiaworks.protobuf.extras.serde.AbstractDynamicSerializer;
import dev.appiaworks.protobuf.extras.serde.Codegen;
import dev.appiaworks.protobuf.extras.serde.ExactScalars;
import dev.appiaworks.protobuf.extras.serde.JsonFactories;
import dev.appiaworks.protobuf.extras.serde.JsonWireTranscoder;
import dev.appiaworks.protobuf.extras.serde.ProtoJsonMapping;
import dev.appiaworks.protobuf.extras.serde.ProtoMapConverter;
import dev.appiaworks.protobuf.extras.serde.WireBuffer;
import dev.appiaworks.shiguchi.config.GatewayProperties;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import tools.jackson.core.JsonParser;
import tools.jackson.core.json.JsonFactory;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

/**
 * One table of values an integer field must not take, run through every decoder tier with strict
 * input off and on: a decoder that changed the value would send the backend something other than
 * what was authorized.
 */
class IntegerIntegrityParityTest {

    private static final JsonFactory JSON = JsonFactories.create();
    private static final ObjectMapper MAPPER = JsonMapper.builder().build();

    private enum Kind {
        INT32(FieldDescriptorProto.Type.TYPE_INT32, "-2147483648", "2147483647", "-2147483649", "2147483648"),
        SINT32(FieldDescriptorProto.Type.TYPE_SINT32, "-2147483648", "2147483647", "-2147483649", "2147483648"),
        SFIXED32(FieldDescriptorProto.Type.TYPE_SFIXED32, "-2147483648", "2147483647", "-2147483649", "2147483648"),
        UINT32(FieldDescriptorProto.Type.TYPE_UINT32, "0", "4294967295", "-1", "4294967296"),
        FIXED32(FieldDescriptorProto.Type.TYPE_FIXED32, "0", "4294967295", "-1", "4294967296"),
        INT64(
                FieldDescriptorProto.Type.TYPE_INT64,
                "-9223372036854775808",
                "9223372036854775807",
                "-9223372036854775809",
                "9223372036854775808"),
        SINT64(
                FieldDescriptorProto.Type.TYPE_SINT64,
                "-9223372036854775808",
                "9223372036854775807",
                "-9223372036854775809",
                "9223372036854775808"),
        SFIXED64(
                FieldDescriptorProto.Type.TYPE_SFIXED64,
                "-9223372036854775808",
                "9223372036854775807",
                "-9223372036854775809",
                "9223372036854775808"),
        UINT64(FieldDescriptorProto.Type.TYPE_UINT64, "0", "18446744073709551615", "-1", "18446744073709551616"),
        FIXED64(FieldDescriptorProto.Type.TYPE_FIXED64, "0", "18446744073709551615", "-1", "18446744073709551616");

        final FieldDescriptorProto.Type type;
        final String min;
        final String max;
        final String below;
        final String above;

        Kind(FieldDescriptorProto.Type type, String min, String max, String below, String above) {
            this.type = type;
            this.min = min;
            this.max = max;
            this.below = below;
            this.above = above;
        }

        String field() {
            return name().toLowerCase(java.util.Locale.ROOT);
        }

        String wrapper() {
            return switch (this) {
                case INT32 -> "Int32Value";
                case UINT32 -> "UInt32Value";
                case INT64 -> "Int64Value";
                case UINT64 -> "UInt64Value";
                default -> null;
            };
        }
    }

    private static final Descriptor TYPE = build();

    @AfterEach
    void restoreDefaults() {
        ProtoJsonMapping.install(ProtoJsonMapping.DEFAULTS);
    }

    /** Every place a value of this kind can sit, as a JSON document with {@code %s} for the value. */
    private static List<String> positions(Kind k) {
        List<String> out = new ArrayList<>(List.of(
                "{\"v_" + k.field() + "\":%s}",
                "{\"r_" + k.field() + "\":[%s]}",
                "{\"mv_" + k.field() + "\":{\"a\":%s}}",
                "{\"child\":{\"v_" + k.field() + "\":%s}}"));
        if (k.wrapper() != null) out.add("{\"w_" + k.field() + "\":%s}");
        return out;
    }

    static Stream<Arguments> rejected() {
        return Stream.of(Kind.values()).flatMap(k -> {
            List<String> values = new ArrayList<>(List.of(
                    k.below,
                    k.above,
                    "\"" + k.below + "\"",
                    "\"" + k.above + "\"",
                    "36893488147419103232",
                    "1.5",
                    "\"1.5\"",
                    "1e400",
                    "\"abc\"",
                    "\"\"",
                    "true",
                    "{}",
                    "[1]"));
            Stream<Arguments> fields = positions(k).stream()
                    .flatMap(position -> values.stream().map(v -> Arguments.of(k, position.formatted(v))));
            Stream<Arguments> keys = Stream.of(k.below, k.above, "1.5", "abc", "")
                    .map(key -> Arguments.of(k, "{\"mk_" + k.field() + "\":{\"" + key + "\":\"a\"}}"));
            Stream<Arguments> scalarForArray = Stream.of(
                    Arguments.of(k, "{\"r_" + k.field() + "\":5}"),
                    Arguments.of(k, "{\"mv_" + k.field() + "\":5}"),
                    Arguments.of(k, "{\"mk_" + k.field() + "\":5}"));
            return Stream.concat(Stream.concat(fields, keys), scalarForArray);
        });
    }

    static Stream<Arguments> accepted() {
        return Stream.of(Kind.values())
                .flatMap(k -> Stream.of(k.min, k.max, "0", "7")
                        .flatMap(v -> Stream.concat(
                                        positions(k).stream()
                                                .flatMap(p -> Stream.of(p.formatted(v), p.formatted("\"" + v + "\""))),
                                        Stream.of("{\"mk_" + k.field() + "\":{\"" + v + "\":\"a\"}}"))
                                .map(json -> Arguments.of(k, json))));
    }

    @ParameterizedTest(name = "{0} {1}")
    @MethodSource("rejected")
    @DisplayName("GIVEN a value an integer field cannot hold WHEN any tier decodes it SHOULD refuse, strict or not")
    void given_unfittingValue_when_anyTierDecodes_should_refuse(Kind kind, String json) throws Exception {
        for (boolean strict : new boolean[] {false, true}) {
            install(strict);
            Map<?, ?> map = MAPPER.readValue(json, Map.class);

            // A bare -1 in a uint32 is also how a Java map carries 4294967295, so the converters take
            // it; what reads client input refuses it first, as ExactScalars does here.
            boolean javaForm =
                    (kind == Kind.UINT32 || kind == Kind.FIXED32) && (json.contains(":-1}") || json.contains("[-1]"));
            assertThat(ExactScalars.find(map, TYPE))
                    .as("gateway boundary, strict=%s", strict)
                    .isNotNull();
            if (!javaForm) {
                assertThat(failureOf(() -> fromMapReflective(map)))
                        .as("reflective converter, strict=%s", strict)
                        .isNotNull();
            }
            assertThat(transcode(json)).as("wire transcoder, strict=%s", strict).isNull();
            if (Codegen.available()) {
                AbstractDynamicSerializer serializer = new DynamicSerializerFactory().compileDescriptor(TYPE);
                if (!javaForm) {
                    assertThat(failureOf(() -> serializer.fromMap(cast(map), DynamicMessage.newBuilder(TYPE))))
                            .as("compiled fromMap, strict=%s", strict)
                            .isNotNull();
                }
                assertThat(failureOf(() -> parse(serializer, json)))
                        .as("compiled parser, strict=%s", strict)
                        .isNotNull();
            }
        }
    }

    @ParameterizedTest(name = "{0} {1}")
    @MethodSource("accepted")
    @DisplayName("GIVEN a value in range in plain decimal WHEN any tier decodes it SHOULD build the same message")
    void given_fittingValue_when_anyTierDecodes_should_agree(Kind kind, String json) throws Exception {
        for (boolean strict : new boolean[] {false, true}) {
            install(strict);
            Map<?, ?> map = MAPPER.readValue(json, Map.class);
            DynamicMessage expected = fromMapReflective(map);

            assertThat(transcode(json)).as("wire transcoder, strict=%s", strict).isEqualTo(expected);
            if (Codegen.available()) {
                AbstractDynamicSerializer serializer = new DynamicSerializerFactory().compileDescriptor(TYPE);
                assertThat(serializer.fromMap(cast(map), DynamicMessage.newBuilder(TYPE)))
                        .as("compiled fromMap, strict=%s", strict)
                        .isEqualTo(expected);
                assertThat(parse(serializer, json))
                        .as("compiled parser, strict=%s", strict)
                        .isEqualTo(expected);
            }
        }
    }

    @ParameterizedTest
    @MethodSource("strictFlags")
    @DisplayName("GIVEN the code generator WHEN the table runs SHOULD cover the compiled tiers")
    void given_tableRun_when_codegenExpected_should_haveIt(boolean strict) {
        Assumptions.assumeTrue(Runtime.version().feature() >= 25);
        assertThat(Codegen.available()).isTrue();
    }

    static Stream<Boolean> strictFlags() {
        return Stream.of(false, true);
    }

    private static void install(boolean strict) {
        GatewayProperties properties = new GatewayProperties();
        properties.getJson().setStrictInput(strict);
        new ProtoJsonMappingConfigurer(
                properties,
                new DefaultListableBeanFactory()
                        .getBeanProvider(dev.appiaworks.protobuf.extras.ProtoScalarCodec.class));
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> cast(Map<?, ?> map) {
        return (Map<String, Object>) map;
    }

    private static DynamicMessage fromMapReflective(Map<?, ?> map) {
        return ProtoMapConverter.dynamicFromMap(cast(map), TYPE);
    }

    private static DynamicMessage parse(AbstractDynamicSerializer serializer, String json) throws Exception {
        try (JsonParser p = JSON.createParser(json)) {
            p.nextToken();
            return serializer.deserialize(p, DynamicMessage.newBuilder(TYPE));
        }
    }

    /** The message the transcoder's bytes parse to, or null when it bails to the Map path. */
    private static DynamicMessage transcode(String json) throws Exception {
        JsonWireTranscoder transcoder = new JsonWireTranscoder();
        JsonWireTranscoder.Program program = transcoder.programFor(TYPE);
        assertThat(program).isNotNull();
        WireBuffer out = new WireBuffer();
        return transcoder.transcode(program, json, out, false) < 0
                ? null
                : DynamicMessage.parseFrom(TYPE, out.toByteArray());
    }

    private interface Decode {
        Object run() throws Exception;
    }

    private static Throwable failureOf(Decode decode) {
        try {
            decode.run();
            return null;
        } catch (Exception e) {
            return e;
        }
    }

    private static Descriptor build() {
        DescriptorProto.Builder message = DescriptorProto.newBuilder().setName("Ints");
        int n = 1;
        for (Kind k : Kind.values()) {
            message.addField(field("v_" + k.field(), n++, k.type));
            message.addField(field("r_" + k.field(), n++, k.type).setLabel(FieldDescriptorProto.Label.LABEL_REPEATED));
        }
        n = 40;
        for (Kind k : Kind.values()) {
            for (boolean keyed : new boolean[] {false, true}) {
                String name = (keyed ? "mk_" : "mv_") + k.field();
                String entry = entryName(name);
                message.addNestedType(DescriptorProto.newBuilder()
                        .setName(entry)
                        .setOptions(MessageOptions.newBuilder().setMapEntry(true))
                        .addField(field("key", 1, keyed ? k.type : FieldDescriptorProto.Type.TYPE_STRING))
                        .addField(field("value", 2, keyed ? FieldDescriptorProto.Type.TYPE_STRING : k.type)));
                message.addField(field(name, n++, FieldDescriptorProto.Type.TYPE_MESSAGE)
                        .setLabel(FieldDescriptorProto.Label.LABEL_REPEATED)
                        .setTypeName(".ints.Ints." + entry));
            }
            if (k.wrapper() != null) {
                message.addField(field("w_" + k.field(), n++, FieldDescriptorProto.Type.TYPE_MESSAGE)
                        .setTypeName(".google.protobuf." + k.wrapper()));
            }
        }
        message.addField(
                field("child", n, FieldDescriptorProto.Type.TYPE_MESSAGE).setTypeName(".ints.Ints"));
        try {
            return FileDescriptor.buildFrom(
                            FileDescriptorProto.newBuilder()
                                    .setName("ints.proto")
                                    .setPackage("ints")
                                    .setSyntax("proto3")
                                    .addDependency("google/protobuf/wrappers.proto")
                                    .addMessageType(message)
                                    .addEnumType(EnumDescriptorProto.newBuilder()
                                            .setName("Unused")
                                            .addValue(EnumValueDescriptorProto.newBuilder()
                                                    .setName("UNUSED")
                                                    .setNumber(0)))
                                    .build(),
                            new FileDescriptor[] {WrappersProto.getDescriptor()})
                    .findMessageTypeByName("Ints");
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static String entryName(String field) {
        StringBuilder out = new StringBuilder();
        for (String part : field.split("_")) {
            out.append(Character.toUpperCase(part.charAt(0))).append(part.substring(1));
        }
        return out.append("Entry").toString();
    }

    private static FieldDescriptorProto.Builder field(String name, int number, FieldDescriptorProto.Type type) {
        return FieldDescriptorProto.newBuilder()
                .setName(name)
                .setNumber(number)
                .setType(type)
                .setLabel(FieldDescriptorProto.Label.LABEL_OPTIONAL);
    }
}
