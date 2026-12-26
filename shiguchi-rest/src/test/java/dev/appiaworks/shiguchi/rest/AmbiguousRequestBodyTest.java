package dev.appiaworks.shiguchi.rest;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.google.protobuf.DescriptorProtos.DescriptorProto;
import com.google.protobuf.DescriptorProtos.FieldDescriptorProto;
import com.google.protobuf.DescriptorProtos.FileDescriptorProto;
import com.google.protobuf.DescriptorProtos.OneofDescriptorProto;
import com.google.protobuf.Descriptors.Descriptor;
import com.google.protobuf.Descriptors.FileDescriptor;
import com.google.protobuf.DynamicMessage;
import com.google.protobuf.StructProto;
import dev.appiaworks.protobuf.extras.serde.ProtoMapConverter;
import dev.appiaworks.shiguchi.routing.ServiceEndpointContext;
import dev.appiaworks.shiguchi.serde.DynamicProtoSerde;
import dev.appiaworks.shiguchi.serde.SerdeSelector;
import dev.appiaworks.shiguchi.serde.StaticSerdeDetector;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

/** One case table, run through every request decoder: a body that can be read two ways is refused. */
class AmbiguousRequestBodyTest {

    private static Descriptor input;
    private static Descriptor wrapper;

    private final GrpcRequestBuilder builder = new GrpcRequestBuilder();
    private final DirectRequestEncoder encoder = new DirectRequestEncoder(false);

    static Stream<String> ambiguous() {
        return Stream.of(
                // the same key twice
                "{\"userId\":\"a\",\"userId\":\"b\"}",
                "{\"userId\":null,\"userId\":\"b\"}",
                "{\"labels\":{\"k\":\"1\",\"k\":\"2\"}}",
                "{\"labels\":{\"k\":null,\"k\":\"2\"}}",
                "{\"meta\":{\"k\":1,\"k\":2}}",
                "{\"meta\":{\"a\":[{\"k\":1,\"k\":2}]}}",
                "{\"anyValue\":{\"k\":null,\"k\":2}}",
                "{\"unknown\":1,\"unknown\":2}",
                "{\"unknown\":{\"k\":1,\"k\":2}}",
                "{\"unknown\":[{\"k\":1,\"k\":2}]}",
                "{\"child\":{\"userId\":\"a\",\"userId\":\"b\"}}",
                // one field under both spellings
                "{\"user_id\":\"a\",\"userId\":\"b\"}",
                "{\"userId\":\"a\",\"user_id\":\"a\"}",
                "{\"user_id\":null,\"userId\":\"b\"}",
                "{\"user_id\":\"a\",\"userId\":null}",
                "{\"user_id\":null,\"userId\":null}",
                "{\"child\":{\"user_id\":\"a\",\"userId\":\"b\"}}",
                "{\"child\":{\"child\":{\"userId\":null,\"user_id\":\"b\"}}}",
                "{\"kids\":[{\"userId\":\"a\"},{\"userId\":\"a\",\"user_id\":\"b\"}]}",
                "{\"byId\":{\"k\":{\"userId\":\"a\",\"user_id\":\"b\"}}}",
                "{\"by_id\":{},\"byId\":{}}",
                // two members of one oneof
                "{\"firstChoice\":\"a\",\"secondChoice\":\"b\"}",
                "{\"second_choice\":\"b\",\"firstChoice\":\"a\"}",
                // content after the value
                "{\"userId\":\"a\"} {\"userId\":\"b\"}",
                "{\"userId\":\"a\"}x",
                "{\"userId\":\"a\"}}",
                "{\"userId\":\"a\"},",
                "{} {\"userId\":\"b\"}");
    }

    static Stream<String> unambiguous() {
        return Stream.of(
                "{\"labels\":{\"user_id\":\"1\",\"userId\":\"2\"}}",
                "{\"byId\":{\"user_id\":{},\"userId\":{}}}",
                "{\"meta\":{\"user_id\":1,\"userId\":2}}",
                "{\"anyValue\":{\"user_id\":1,\"userId\":{\"a_b\":1,\"aB\":2}}}",
                "{\"unknown\":{\"user_id\":1,\"userId\":2}}",
                "{\"user_id\":\"a\",\"child\":{\"userId\":\"b\"}}",
                "{\"kids\":[{\"userId\":\"a\"},{\"user_id\":\"b\"}]}",
                "{\"firstChoice\":\"a\",\"secondChoice\":null}",
                "{\"userId\":\"a\",\"optNote\":\"n\",\"count\":1}",
                "{\"userId\":\"a\"}  \r\n");
    }

    @ParameterizedTest
    @MethodSource("ambiguous")
    @DisplayName("GIVEN an ambiguous body WHEN decoded to the request map SHOULD refuse it")
    void given_ambiguousBody_when_mapDecoded_should_refuse(String body) {
        assertThatThrownBy(() -> builder.buildRequestMap(input, Map.of(), Map.of(), body))
                .isInstanceOfAny(io.grpc.StatusRuntimeException.class, tools.jackson.core.JacksonException.class);
    }

    @ParameterizedTest
    @MethodSource("ambiguous")
    @DisplayName("GIVEN an ambiguous value for a named body field WHEN decoded SHOULD refuse it")
    void given_ambiguousNamedBody_when_mapDecoded_should_refuse(String body) {
        assertThatThrownBy(() -> builder.buildRequestMap(wrapper, Map.of(), Map.of(), body, "payload"))
                .isInstanceOfAny(io.grpc.StatusRuntimeException.class, tools.jackson.core.JacksonException.class);
    }

    @ParameterizedTest
    @MethodSource("ambiguous")
    @DisplayName("GIVEN an ambiguous body WHEN encoded straight to the wire SHOULD leave it to the map path")
    void given_ambiguousBody_when_directEncoded_should_bail(String body) {
        assertThat(encoder.encode(input, Map.of(), Map.of(), body, "*")).isNull();
    }

    @ParameterizedTest
    @MethodSource("ambiguous")
    @DisplayName("GIVEN an ambiguous body WHEN deserialized from JSON text SHOULD refuse it")
    void given_ambiguousBody_when_textDeserialized_should_refuse(String body) {
        var serde = new SerdeSelector(new StaticSerdeDetector(), org.mockito.Mockito.mock(DynamicProtoSerde.class));
        var ctx = org.mockito.Mockito.mock(ServiceEndpointContext.class);

        assertThatThrownBy(() -> serde.deserialize(
                        body, input, ctx, com.google.protobuf.util.JsonFormat.TypeRegistry.getEmptyTypeRegistry()))
                .isInstanceOfSatisfying(
                        io.grpc.StatusRuntimeException.class,
                        ex -> assertThat(ex.getStatus().getCode()).isEqualTo(io.grpc.Status.Code.INVALID_ARGUMENT));
    }

    @ParameterizedTest
    @MethodSource("unambiguous")
    @DisplayName("GIVEN an unambiguous body WHEN deserialized from JSON text SHOULD accept it")
    void given_unambiguousBody_when_textDeserialized_should_accept(String body) {
        var serde = new SerdeSelector(new StaticSerdeDetector(), org.mockito.Mockito.mock(DynamicProtoSerde.class));
        var ctx = org.mockito.Mockito.mock(ServiceEndpointContext.class);

        org.assertj.core.api.Assertions.assertThatCode(() -> serde.deserialize(
                        body, input, ctx, com.google.protobuf.util.JsonFormat.TypeRegistry.getEmptyTypeRegistry()))
                .doesNotThrowAnyException();
    }

    @Test
    @DisplayName("GIVEN a map or Struct as the named body field WHEN decoded SHOULD apply the rule to its type")
    void given_mapOrStructAsNamedBody_when_decoded_should_followType() throws Exception {
        builder.buildRequestMap(input, Map.of(), Map.of(), "{\"user_id\":1,\"userId\":2}", "meta");
        builder.buildRequestMap(input, Map.of(), Map.of(), "{\"user_id\":{},\"userId\":{}}", "byId");

        assertThatThrownBy(() -> builder.buildRequestMap(
                        input, Map.of(), Map.of(), "{\"k\":{\"userId\":\"a\",\"user_id\":\"b\"}}", "byId"))
                .isInstanceOf(io.grpc.StatusRuntimeException.class);
    }

    @ParameterizedTest
    @MethodSource("unambiguous")
    @DisplayName("GIVEN an unambiguous body WHEN decoded by either path SHOULD accept it and agree")
    void given_unambiguousBody_when_decoded_should_accept(String body) throws Exception {
        byte[] wire = encoder.encode(input, Map.of(), Map.of(), body, "*");
        var mapped = ProtoMapConverter.dynamicFromMap(builder.buildRequestMap(input, Map.of(), Map.of(), body), input);

        assertThat(wire).as("taken by the direct path").isNotNull();
        assertThat(DynamicMessage.parseFrom(input, wire)).isEqualTo(mapped);
        builder.buildRequestMap(wrapper, Map.of(), Map.of(), body, "payload");
    }

    @Test
    @DisplayName("GIVEN a codec-decoded map with both spellings WHEN bound SHOULD refuse it")
    void given_bothSpellingsFromCodec_when_bound_should_refuse() {
        Map<String, Object> decoded = Map.of("kids", List.of(Map.of("userId", "a", "user_id", "b")));

        assertThatThrownBy(() -> builder.buildRequestMapFromDecoded(input, Map.of(), Map.of(), decoded))
                .isInstanceOf(io.grpc.StatusRuntimeException.class)
                .hasMessageContaining("user_id");
    }

    @Test
    @DisplayName("GIVEN a field both spellings and a query for it WHEN decoded SHOULD still refuse the body")
    void given_bothSpellingsAndQuery_when_decoded_should_refuse() {
        assertThatThrownBy(() -> builder.buildRequestMap(
                        input, Map.of(), Map.of("user_id", "q"), "{\"user_id\":\"a\",\"userId\":\"b\"}"))
                .isInstanceOf(io.grpc.StatusRuntimeException.class);
    }

    @Test
    @DisplayName("GIVEN a merge body ambiguous only for a later source WHEN decoded SHOULD refuse it")
    void given_ambiguityInLaterSource_when_mergeDecoded_should_refuse() {
        var first = wrapper;

        assertThatThrownBy(() -> builder.buildMergeRequestMap(
                        List.of(first, input), Map.of(), Map.of(), "{\"user_id\":\"a\",\"userId\":\"b\"}"))
                .isInstanceOf(io.grpc.StatusRuntimeException.class);
    }

    @Test
    @DisplayName("GIVEN a query for the other oneof member WHEN decoded by either path SHOULD refuse it")
    void given_queryForOtherOneofMember_when_decoded_should_refuse() throws Exception {
        for (String[] pair : new String[][] {{"firstChoice", "second_choice"}, {"second_choice", "firstChoice"}}) {
            String body = "{\"" + pair[0] + "\":\"body\"}";
            Map<String, String> query = Map.of(pair[1], "query");

            assertThat(encoder.encode(input, Map.of(), query, body, "*")).isNull();
            assertRefused(builder.buildRequestMap(input, Map.of(), query, body));
        }
    }

    @Test
    @DisplayName("GIVEN GraphQL arguments with two oneof members WHEN turned into a message SHOULD refuse them")
    void given_twoOneofMembersAsArguments_when_converted_should_refuse() {
        assertRefused(Map.of("firstChoice", "a", "secondChoice", "b"));
        assertRefused(Map.of("child", Map.of("firstChoice", "a", "second_choice", "b")));
        assertRefused(Map.of("kids", List.of(Map.of(), Map.of("firstChoice", "a", "secondChoice", "b"))));
        assertRefused(Map.of("byId", Map.of("k", Map.of("firstChoice", "a", "secondChoice", "b"))));
    }

    private static void assertRefused(Map<String, Object> request) {
        var serde = new SerdeSelector(new StaticSerdeDetector(), org.mockito.Mockito.mock(DynamicProtoSerde.class));
        var ctx = org.mockito.Mockito.mock(ServiceEndpointContext.class);

        assertThatThrownBy(() -> ClientInput.toMessage(serde, request, input, ctx))
                .isInstanceOfSatisfying(
                        io.grpc.StatusRuntimeException.class,
                        ex -> assertThat(ex.getStatus().getCode()).isEqualTo(io.grpc.Status.Code.INVALID_ARGUMENT))
                .hasMessageContaining("members of the oneof a.Request.choice");
    }

    @BeforeAll
    static void buildDescriptors() throws Exception {
        var request = DescriptorProto.newBuilder()
                .setName("Request")
                .addOneofDecl(OneofDescriptorProto.newBuilder().setName("choice"))
                .addOneofDecl(OneofDescriptorProto.newBuilder().setName("_opt_note"))
                .addField(string("user_id", 1))
                .addField(message("child", 2, ".a.Request"))
                .addField(message("kids", 3, ".a.Request").setLabel(FieldDescriptorProto.Label.LABEL_REPEATED))
                .addField(message("labels", 4, ".a.Request.LabelsEntry")
                        .setLabel(FieldDescriptorProto.Label.LABEL_REPEATED))
                .addField(
                        message("by_id", 5, ".a.Request.ByIdEntry").setLabel(FieldDescriptorProto.Label.LABEL_REPEATED))
                .addField(message("meta", 6, ".google.protobuf.Struct"))
                .addField(message("any_value", 7, ".google.protobuf.Value"))
                .addField(string("first_choice", 8).setOneofIndex(0))
                .addField(string("second_choice", 9).setOneofIndex(0))
                .addField(string("opt_note", 10).setOneofIndex(1).setProto3Optional(true))
                .addField(string("count", 11).setType(FieldDescriptorProto.Type.TYPE_INT32))
                .addNestedType(entry("LabelsEntry", string("value", 2)))
                .addNestedType(entry("ByIdEntry", message("value", 2, ".a.Request")));
        var file = FileDescriptor.buildFrom(
                FileDescriptorProto.newBuilder()
                        .setName("ambiguous.proto")
                        .setPackage("a")
                        .setSyntax("proto3")
                        .addDependency("google/protobuf/struct.proto")
                        .addMessageType(request)
                        .addMessageType(DescriptorProto.newBuilder()
                                .setName("Wrapper")
                                .addField(message("payload", 1, ".a.Request")))
                        .build(),
                new FileDescriptor[] {StructProto.getDescriptor()});
        input = file.findMessageTypeByName("Request");
        wrapper = file.findMessageTypeByName("Wrapper");
    }

    private static DescriptorProto entry(String name, FieldDescriptorProto.Builder value) {
        return DescriptorProto.newBuilder()
                .setName(name)
                .setOptions(com.google.protobuf.DescriptorProtos.MessageOptions.newBuilder()
                        .setMapEntry(true))
                .addField(string("key", 1))
                .addField(value)
                .build();
    }

    private static FieldDescriptorProto.Builder string(String name, int number) {
        return FieldDescriptorProto.newBuilder()
                .setName(name)
                .setNumber(number)
                .setType(FieldDescriptorProto.Type.TYPE_STRING)
                .setLabel(FieldDescriptorProto.Label.LABEL_OPTIONAL);
    }

    private static FieldDescriptorProto.Builder message(String name, int number, String type) {
        return string(name, number)
                .setType(FieldDescriptorProto.Type.TYPE_MESSAGE)
                .setTypeName(type);
    }
}
