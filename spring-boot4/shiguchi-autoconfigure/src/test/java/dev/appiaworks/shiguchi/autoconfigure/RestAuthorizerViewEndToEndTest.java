package dev.appiaworks.shiguchi.autoconfigure;

import static org.assertj.core.api.Assertions.assertThat;

import com.google.api.AnnotationsProto;
import com.google.api.HttpProto;
import com.google.api.HttpRule;
import com.google.protobuf.AnyProto;
import com.google.protobuf.DescriptorProtos;
import com.google.protobuf.DescriptorProtos.DescriptorProto;
import com.google.protobuf.DescriptorProtos.EnumDescriptorProto;
import com.google.protobuf.DescriptorProtos.EnumValueDescriptorProto;
import com.google.protobuf.DescriptorProtos.FieldDescriptorProto;
import com.google.protobuf.DescriptorProtos.FileDescriptorProto;
import com.google.protobuf.DescriptorProtos.FileDescriptorSet;
import com.google.protobuf.DescriptorProtos.MessageOptions;
import com.google.protobuf.DescriptorProtos.MethodDescriptorProto;
import com.google.protobuf.DescriptorProtos.MethodOptions;
import com.google.protobuf.DescriptorProtos.OneofDescriptorProto;
import com.google.protobuf.DescriptorProtos.ServiceDescriptorProto;
import com.google.protobuf.Descriptors.Descriptor;
import com.google.protobuf.Descriptors.FileDescriptor;
import com.google.protobuf.DynamicMessage;
import com.google.protobuf.FieldMaskProto;
import com.google.protobuf.WrappersProto;
import dev.appiaworks.shiguchi.authz.AuthorizationRequest;
import dev.appiaworks.shiguchi.authz.GatewayAuthorizer;
import dev.appiaworks.shiguchi.serde.DynamicMessageMarshaller;
import io.grpc.MethodDescriptor.MethodType;
import io.grpc.Server;
import io.grpc.ServerBuilder;
import io.grpc.ServerCallHandler;
import io.grpc.ServerServiceDefinition;
import io.grpc.stub.ServerCalls;
import io.grpc.stub.StreamObserver;
import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.SpringBootConfiguration;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Bean;
import org.springframework.core.env.Environment;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.core.publisher.Mono;

/**
 * What a {@code GatewayAuthorizer} is shown ({@code arguments}, {@code body}) against the message the
 * backend receives: a request where the two could mean different things is answered 400.
 */
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"shiguchi.ui.enabled=false", "shiguchi.graphql.enabled=false", "shiguchi.openapi.enabled=false"})
@DisplayName("What the authorizer sees and what the backend gets, on the REST surface end to end (Boot 4)")
class RestAuthorizerViewEndToEndTest {

    @SpringBootConfiguration
    @EnableAutoConfiguration
    static class TestApp {
        @Bean
        GatewayAuthorizer recordingAuthorizer() {
            return request -> {
                SEEN.set(request);
                return Mono.empty();
            };
        }
    }

    private static final AtomicReference<AuthorizationRequest> SEEN = new AtomicReference<>();

    private static final List<DynamicMessage> RECEIVED = new CopyOnWriteArrayList<>();

    private static final FileDescriptor FILE = buildFile();
    private static final Descriptor REQUEST = FILE.findMessageTypeByName("Plain");
    private static final Descriptor WITH_ANY = FILE.findMessageTypeByName("Req");
    private static final Descriptor RESPONSE = FILE.findMessageTypeByName("Res");
    private static final Descriptor PAGED = FILE.findMessageTypeByName("Paged");
    private static final Server BACKEND = startBackend();
    private static final Path PB_FILE = writeDescriptorSet();

    @org.springframework.test.context.DynamicPropertySource
    static void backend(org.springframework.test.context.DynamicPropertyRegistry registry) {
        registry.add("shiguchi.services[0].name", () -> "things");
        registry.add("shiguchi.services[0].mode", () -> "PB_FILE");
        registry.add("shiguchi.services[0].pb-descriptor-path", () -> PB_FILE.toString());
        registry.add("shiguchi.services[0].host", () -> "localhost");
        registry.add("shiguchi.services[0].port", () -> BACKEND.getPort());
    }

    @AfterAll
    static void stop() throws IOException {
        BACKEND.shutdownNow();
        Files.deleteIfExists(PB_FILE);
    }

    private WebClient client;

    @Autowired
    private Environment environment;

    @BeforeEach
    void setup() {
        client = WebClient.create("http://localhost:" + environment.getRequiredProperty("local.server.port"));
        RECEIVED.clear();
        SEEN.set(null);
    }

    /** Encoded straight to the wire, through the request map, and server-streaming. */
    private static final List<String> ROUTES = List.of("/v1/direct", "/v1/paged", "/v1/stream");

    private static Stream<Arguments> onEveryRoute(String... values) {
        return ROUTES.stream().flatMap(route -> Stream.of(values).map(value -> Arguments.of(route, value)));
    }

    static Stream<Arguments> notText() {
        return onEveryRoute(
                "{\"id\":1e1}",
                "{\"id\":1.0}",
                "{\"id\":12345678901234567890}",
                "{\"id\":42}",
                "{\"id\":true}",
                "{\"id\":[\"a\"]}",
                "{\"id\":{\"a\":1}}",
                "{\"id\":\"a\\ud800\"}",
                "{\"tags\":[1,\"b\"]}",
                "{\"tags\":\"a\"}",
                "{\"labels\":{\"k\":1}}",
                "{\"labels\":{\"\\udc00\":\"v\"}}",
                "{\"child\":{\"id\":42}}",
                "{\"wrapped\":1e1}",
                "{\"wrapped\":true}",
                "{\"wrapped\":{\"a\":1}}",
                "{\"wrapped\":[\"a\"]}",
                "{\"data\":5}",
                "{\"data\":true}",
                "{\"mask\":5}",
                "{\"mask\":[\"a\"]}",
                "{\"mask\":{\"paths\":[1e1]}}",
                "{\"mask\":{\"paths\":[\"a\",null]}}",
                "{\"scope\":true}");
    }

    @ParameterizedTest(name = "{0} {1}")
    @MethodSource("notText")
    @DisplayName("GIVEN a value the text field cannot hold as sent WHEN posted SHOULD answer 400, not drop it")
    void GIVEN_nonTextValue_WHEN_posted_SHOULD_refuse(String route, String body) {
        assertThat(post(route, body)).isEqualTo(400);
        assertThat(RECEIVED).isEmpty();
    }

    static Stream<Arguments> notAnObject() {
        return onEveryRoute("{\"child\":5}", "{\"child\":\"a\"}", "{\"child\":[]}", "{\"child\":true}");
    }

    @ParameterizedTest(name = "{0} {1}")
    @MethodSource("notAnObject")
    @DisplayName("GIVEN a non-object for a message field WHEN posted SHOULD answer 400")
    void GIVEN_nonObjectForMessage_WHEN_posted_SHOULD_refuse(String route, String body) {
        assertThat(post(route, body)).isEqualTo(400);
        assertThat(RECEIVED).isEmpty();
    }

    static Stream<Arguments> text() {
        return onEveryRoute("1e1", "12345678901234567890", "", "\ud83d\ude00 ok");
    }

    @ParameterizedTest(name = "{0} {1}")
    @MethodSource("text")
    @DisplayName("GIVEN text WHEN posted SHOULD hand the backend the text the authorizer saw")
    void GIVEN_text_WHEN_posted_SHOULD_reachBackendUnchanged(String route, String text) {
        String body = "{\"id\":\"" + text + "\"}";

        assertThat(post(route, body)).isEqualTo(200);

        assertThat(SEEN.get().body()).isEqualTo(body);
        assertThat(RECEIVED)
                .singleElement()
                .satisfies(m ->
                        assertThat(m.getField(REQUEST.findFieldByName("id"))).isEqualTo(text));
    }

    static Stream<Arguments> twoMembers() {
        return Stream.concat(
                ROUTES.stream()
                        .flatMap(route -> Stream.of(
                                Arguments.of(route + "?user_id=a&group_id=b", "{}"),
                                Arguments.of(route + "?groupId=b&user_id=a", "{}"),
                                Arguments.of(route + "?child.user_id=a&child.group_id=b", "{}"),
                                Arguments.of(route + "?group_id=b", "{\"userId\":\"a\"}"),
                                Arguments.of(route + "?child.group_id=b", "{\"child\":{\"userId\":\"a\"}}"),
                                Arguments.of(route, "{\"userId\":\"a\",\"groupId\":\"b\"}"))),
                Stream.of(
                        Arguments.of("/v1/users/a?group_id=b", "{}"),
                        Arguments.of("/v1/users/a", "{\"groupId\":\"b\"}")));
    }

    @ParameterizedTest(name = "{0} {1}")
    @MethodSource("twoMembers")
    @DisplayName("GIVEN two members of one oneof in any part of the request WHEN sent SHOULD answer 400")
    void GIVEN_twoOneofMembers_WHEN_sent_SHOULD_refuse(String uri, String body) {
        assertThat(post(uri, body)).isEqualTo(400);
        assertThat(RECEIVED).isEmpty();
    }

    static Stream<Arguments> oneMember() {
        return Stream.concat(
                ROUTES.stream()
                        .flatMap(route -> Stream.of(
                                Arguments.of(route + "?group_id=b", "{}"),
                                Arguments.of(route + "?group_id=b&id=x", "{\"tags\":[\"t\"]}"),
                                Arguments.of(route + "?group_id=b", "{\"userId\":null}"),
                                Arguments.of(route + "?group_id=b", "{\"groupId\":\"body\"}"),
                                Arguments.of(route + "?group_id=b", "{\"child\":{\"userId\":\"a\"}}"))),
                Stream.of(Arguments.of("/v1/users/b?id=x", "{\"userId\":\"body\"}")));
    }

    @ParameterizedTest(name = "{0} {1}")
    @MethodSource("oneMember")
    @DisplayName("GIVEN one member of a oneof WHEN sent SHOULD hand the backend what the authorizer saw")
    void GIVEN_oneOneofMember_WHEN_sent_SHOULD_reachBackend(String uri, String body) {
        assertThat(post(uri, body)).isEqualTo(200);

        String member = uri.startsWith("/v1/users") ? "user_id" : "group_id";
        assertThat(SEEN.get().arguments()).containsEntry(member, "b");
        assertThat(RECEIVED)
                .singleElement()
                .satisfies(m ->
                        assertThat(m.getField(REQUEST.findFieldByName(member))).isEqualTo("b"));
    }

    @Test
    @DisplayName("GIVEN a path variable on a repeated field WHEN sent SHOULD answer 400, not drop it")
    void GIVEN_pathVariableOnRepeatedField_WHEN_sent_SHOULD_refuse() {
        assertThat(post("/v1/tags/a", "{}")).isEqualTo(400);
        assertThat(RECEIVED).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"/v1/direct?id", "/v1/paged?id", "/v1/stream?id"})
    @DisplayName("GIVEN a query parameter without a value WHEN sent SHOULD leave the field unset")
    void GIVEN_queryWithoutValue_WHEN_sent_SHOULD_leaveUnset(String uri) {
        assertThat(post(uri, "{}")).isEqualTo(200);
        assertThat(RECEIVED).containsExactly(DynamicMessage.getDefaultInstance(REQUEST));
    }

    static Stream<Arguments> withoutValue() {
        return ROUTES.stream()
                .flatMap(route -> Stream.of(
                        Arguments.of(route + "?id", "{\"id\":\"mine\"}", "{\"id\":\"mine\"}"),
                        Arguments.of(route + "?id&id=other", "{\"id\":\"mine\"}", "{\"id\":\"mine\"}"),
                        Arguments.of(
                                route + "?child.id", "{\"child\":{\"id\":\"mine\"}}", "{\"child\":{\"id\":\"mine\"}}"),
                        Arguments.of(route + "?tags", "{\"tags\":[\"a\"]}", "{\"tags\":[\"a\"]}"),
                        Arguments.of(route + "?groupId", "{\"userId\":\"mine\"}", "{\"userId\":\"mine\"}")));
    }

    @ParameterizedTest(name = "{0} {1}")
    @MethodSource("withoutValue")
    @DisplayName("GIVEN a query parameter without a value WHEN sent SHOULD keep the body's, which the authorizer saw")
    void GIVEN_queryWithoutValue_WHEN_bodyHasOne_SHOULD_keepTheBody(String uri, String body, String expected)
            throws Exception {
        assertThat(post(uri, body)).isEqualTo(200);

        assertThat(SEEN.get().arguments().values()).allMatch(java.util.Objects::isNull);
        DynamicMessage.Builder message = DynamicMessage.newBuilder(REQUEST);
        com.google.protobuf.util.JsonFormat.parser().merge(expected, message);
        assertThat(RECEIVED).containsExactly(message.build());
    }

    static Stream<Arguments> partlyWithoutValue() {
        return onEveryRoute("?tags=b&tags", "?tags&tags=b");
    }

    @ParameterizedTest(name = "{0}{1}")
    @MethodSource("partlyWithoutValue")
    @DisplayName("GIVEN one of a repeated field's parameters without a value WHEN sent SHOULD show and send the others")
    void GIVEN_oneOfSeveralWithoutValue_WHEN_sent_SHOULD_sendTheOthers(String route, String query) {
        assertThat(post(route + query, "{\"tags\":[\"body\"]}")).isEqualTo(200);

        assertThat(SEEN.get().arguments()).containsEntry("tags", "b");
        assertThat(RECEIVED)
                .singleElement()
                .satisfies(m ->
                        assertThat(m.getField(REQUEST.findFieldByName("tags"))).isEqualTo(List.of("b")));
    }

    @ParameterizedTest
    @ValueSource(strings = {"?user_id&userId=x", "?userId=x&user_id"})
    @DisplayName("GIVEN one field under both spellings, one without a value WHEN sent SHOULD answer 400")
    void GIVEN_bothSpellingsOneWithoutValue_WHEN_sent_SHOULD_refuse(String query) {
        for (String route : ROUTES)
            assertThat(post(route + query, "{}")).as(route).isEqualTo(400);
        assertThat(RECEIVED).isEmpty();
    }

    static Stream<Arguments> unknownEnumName() {
        return onEveryRoute(
                "{\"scope\":\"NOPE\"}",
                "{\"scope\":\"mine\"}",
                "{\"scope\":\"\"}",
                "{\"scope\":\"1\"}",
                "{\"scopes\":[\"MINE\",\"NOPE\"]}",
                "{\"child\":{\"scope\":\"NOPE\"}}",
                "{\"child\":{\"child\":{\"scopes\":[\"nope\"]}}}",
                "{\"by_name\":{\"k\":\"NOPE\"}}",
                "{\"byName\":{\"k\":\"MINE\",\"j\":\"mine\"}}");
    }

    @ParameterizedTest(name = "{0} {1}")
    @MethodSource("unknownEnumName")
    @DisplayName("GIVEN an enum name the type does not declare WHEN posted SHOULD answer 400 and call nothing")
    void GIVEN_unknownEnumName_WHEN_posted_SHOULD_refuse(String route, String body) {
        assertThat(post(route, body)).isEqualTo(400);
        assertThat(RECEIVED).isEmpty();
    }

    static Stream<Arguments> unknownEnumParameter() {
        return Stream.concat(
                onEveryRoute(
                        "?scope=NOPE",
                        "?scope=mine",
                        "?scope=",
                        "?scope=1",
                        "?scope=99",
                        "?scopes=MINE&scopes=NOPE",
                        "?child.scope=NOPE"),
                Stream.of(Arguments.of("/v1/scopes/NOPE", ""), Arguments.of("/v1/scopes/1", "")));
    }

    @ParameterizedTest(name = "{0}{1}")
    @MethodSource("unknownEnumParameter")
    @DisplayName("GIVEN an unknown enum name in the query or path WHEN sent SHOULD answer 400 and call nothing")
    void GIVEN_unknownEnumParameter_WHEN_sent_SHOULD_refuse(String route, String query) {
        assertThat(post(route + query, "{}")).isEqualTo(400);
        assertThat(RECEIVED).isEmpty();
    }

    static Stream<Arguments> declaredEnum() {
        return Stream.concat(
                onEveryRoute("{\"scope\":\"MINE\"}", "{\"scope\":1}"),
                Stream.of(Arguments.of("/v1/direct?scope=MINE", "{}"), Arguments.of("/v1/scopes/MINE", "{}")));
    }

    @ParameterizedTest(name = "{0} {1}")
    @MethodSource("declaredEnum")
    @DisplayName("GIVEN a declared enum name or number WHEN sent SHOULD hand the backend that value")
    void GIVEN_declaredEnum_WHEN_sent_SHOULD_reachBackend(String uri, String body) {
        assertThat(post(uri, body)).isEqualTo(200);

        assertThat(RECEIVED)
                .singleElement()
                .satisfies(m -> assertThat(
                                m.getField(REQUEST.findFieldByName("scope")).toString())
                        .isEqualTo("MINE"));
    }

    static Stream<Arguments> unknownNumber() {
        return onEveryRoute(
                "{\"scope\":99}", "{\"scopes\":[99]}", "{\"child\":{\"scope\":99}}", "{\"by_name\":{\"k\":99}}");
    }

    @ParameterizedTest(name = "{0} {1}")
    @MethodSource("unknownNumber")
    @DisplayName("GIVEN a number an open enum does not declare WHEN posted SHOULD send it, not the default value")
    void GIVEN_unknownEnumNumber_WHEN_posted_SHOULD_sendTheNumber(String route, String body) throws Exception {
        assertThat(post(route, body)).isEqualTo(200);

        DynamicMessage.Builder expected = DynamicMessage.newBuilder(REQUEST);
        com.google.protobuf.util.JsonFormat.parser().merge(body, expected);
        assertThat(RECEIVED).containsExactly(expected.build());
    }

    @Test
    @DisplayName("GIVEN a packed Any WHEN posted SHOULD not be unpacked, and its own fields read one way")
    void GIVEN_any_WHEN_posted_SHOULD_takeOnlyItsOwnFields() {
        assertThat(post("/v1/any", "{\"any\":{\"type_url\":\"a\",\"typeUrl\":\"b\"}}"))
                .isEqualTo(400);
        assertThat(RECEIVED).isEmpty();

        String packed = "{\"any\":{\"@type\":\"type.googleapis.com/view.Plain\",\"user_id\":\"a\",\"userId\":\"b\"}}";
        assertThat(post("/v1/any", packed)).isEqualTo(200);
        assertThat(RECEIVED)
                .singleElement()
                .satisfies(m -> assertThat(((com.google.protobuf.Message) m.getField(WITH_ANY.findFieldByName("any")))
                                .getAllFields())
                        .isEmpty());
    }

    private int post(String uri, String body) {
        return post(uri, "application/json", body);
    }

    private int post(String uri, String contentType, String body) {
        return client.post()
                .uri(URI.create("http://localhost:" + environment.getRequiredProperty("local.server.port") + uri))
                .header("content-type", contentType)
                .bodyValue(body.getBytes(StandardCharsets.UTF_8))
                .exchangeToMono(r -> r.releaseBody().thenReturn(r.statusCode().value()))
                .block(Duration.ofSeconds(30));
    }

    // ------------------------------------------------------------------ fixtures

    private static MethodDescriptorProto.Builder method(String name, String output, String path) {
        return MethodDescriptorProto.newBuilder()
                .setName(name)
                .setInputType(".view.Plain")
                .setOutputType(output)
                .setOptions(MethodOptions.newBuilder()
                        .setExtension(
                                AnnotationsProto.http,
                                HttpRule.newBuilder().setPost(path).setBody("*").build()));
    }

    private static FieldDescriptorProto.Builder field(String name, int number, FieldDescriptorProto.Type type) {
        return FieldDescriptorProto.newBuilder()
                .setName(name)
                .setNumber(number)
                .setType(type)
                .setLabel(FieldDescriptorProto.Label.LABEL_OPTIONAL);
    }

    private static FileDescriptor buildFile() {
        try {
            FileDescriptorProto proto = FileDescriptorProto.newBuilder()
                    .setName("view/things.proto")
                    .setPackage("view")
                    .setSyntax("proto3")
                    .addDependency("google/api/annotations.proto")
                    .addDependency("google/protobuf/wrappers.proto")
                    .addDependency("google/protobuf/any.proto")
                    .addDependency("google/protobuf/field_mask.proto")
                    .addEnumType(EnumDescriptorProto.newBuilder()
                            .setName("Scope")
                            .addValue(EnumValueDescriptorProto.newBuilder()
                                    .setName("ALL")
                                    .setNumber(0))
                            .addValue(EnumValueDescriptorProto.newBuilder()
                                    .setName("MINE")
                                    .setNumber(1)))
                    .addMessageType(DescriptorProto.newBuilder()
                            .setName("Req")
                            .addOneofDecl(OneofDescriptorProto.newBuilder().setName("target"))
                            .addNestedType(DescriptorProto.newBuilder()
                                    .setName("LabelsEntry")
                                    .setOptions(MessageOptions.newBuilder().setMapEntry(true))
                                    .addField(field("key", 1, FieldDescriptorProto.Type.TYPE_STRING))
                                    .addField(field("value", 2, FieldDescriptorProto.Type.TYPE_STRING)))
                            .addField(field("id", 1, FieldDescriptorProto.Type.TYPE_STRING))
                            .addField(field("tags", 2, FieldDescriptorProto.Type.TYPE_STRING)
                                    .setLabel(FieldDescriptorProto.Label.LABEL_REPEATED))
                            .addField(field("wrapped", 3, FieldDescriptorProto.Type.TYPE_MESSAGE)
                                    .setTypeName(".google.protobuf.StringValue"))
                            .addField(field("data", 4, FieldDescriptorProto.Type.TYPE_BYTES))
                            .addField(field("scope", 5, FieldDescriptorProto.Type.TYPE_ENUM)
                                    .setTypeName(".view.Scope"))
                            .addField(field("scopes", 6, FieldDescriptorProto.Type.TYPE_ENUM)
                                    .setLabel(FieldDescriptorProto.Label.LABEL_REPEATED)
                                    .setTypeName(".view.Scope"))
                            .addField(field("user_id", 7, FieldDescriptorProto.Type.TYPE_STRING)
                                    .setOneofIndex(0))
                            .addField(field("group_id", 8, FieldDescriptorProto.Type.TYPE_STRING)
                                    .setOneofIndex(0))
                            .addField(field("child", 9, FieldDescriptorProto.Type.TYPE_MESSAGE)
                                    .setTypeName(".view.Req"))
                            .addField(field("any", 10, FieldDescriptorProto.Type.TYPE_MESSAGE)
                                    .setTypeName(".google.protobuf.Any"))
                            .addField(field("mask", 11, FieldDescriptorProto.Type.TYPE_MESSAGE)
                                    .setTypeName(".google.protobuf.FieldMask"))
                            .addField(field("labels", 12, FieldDescriptorProto.Type.TYPE_MESSAGE)
                                    .setLabel(FieldDescriptorProto.Label.LABEL_REPEATED)
                                    .setTypeName(".view.Req.LabelsEntry")))
                    .addMessageType(DescriptorProto.newBuilder()
                            .setName("Plain")
                            .addOneofDecl(OneofDescriptorProto.newBuilder().setName("target"))
                            .addNestedType(DescriptorProto.newBuilder()
                                    .setName("LabelsEntry")
                                    .setOptions(MessageOptions.newBuilder().setMapEntry(true))
                                    .addField(field("key", 1, FieldDescriptorProto.Type.TYPE_STRING))
                                    .addField(field("value", 2, FieldDescriptorProto.Type.TYPE_STRING)))
                            .addField(field("id", 1, FieldDescriptorProto.Type.TYPE_STRING))
                            .addField(field("tags", 2, FieldDescriptorProto.Type.TYPE_STRING)
                                    .setLabel(FieldDescriptorProto.Label.LABEL_REPEATED))
                            .addField(field("wrapped", 3, FieldDescriptorProto.Type.TYPE_MESSAGE)
                                    .setTypeName(".google.protobuf.StringValue"))
                            .addField(field("data", 4, FieldDescriptorProto.Type.TYPE_BYTES))
                            .addField(field("scope", 5, FieldDescriptorProto.Type.TYPE_ENUM)
                                    .setTypeName(".view.Scope"))
                            .addField(field("scopes", 6, FieldDescriptorProto.Type.TYPE_ENUM)
                                    .setLabel(FieldDescriptorProto.Label.LABEL_REPEATED)
                                    .setTypeName(".view.Scope"))
                            .addField(field("user_id", 7, FieldDescriptorProto.Type.TYPE_STRING)
                                    .setOneofIndex(0))
                            .addField(field("group_id", 8, FieldDescriptorProto.Type.TYPE_STRING)
                                    .setOneofIndex(0))
                            .addField(field("child", 9, FieldDescriptorProto.Type.TYPE_MESSAGE)
                                    .setTypeName(".view.Plain"))
                            .addField(field("mask", 11, FieldDescriptorProto.Type.TYPE_MESSAGE)
                                    .setTypeName(".google.protobuf.FieldMask"))
                            .addField(field("labels", 12, FieldDescriptorProto.Type.TYPE_MESSAGE)
                                    .setLabel(FieldDescriptorProto.Label.LABEL_REPEATED)
                                    .setTypeName(".view.Plain.LabelsEntry"))
                            .addNestedType(DescriptorProto.newBuilder()
                                    .setName("ByNameEntry")
                                    .setOptions(MessageOptions.newBuilder().setMapEntry(true))
                                    .addField(field("key", 1, FieldDescriptorProto.Type.TYPE_STRING))
                                    .addField(field("value", 2, FieldDescriptorProto.Type.TYPE_ENUM)
                                            .setTypeName(".view.Scope")))
                            .addField(field("by_name", 13, FieldDescriptorProto.Type.TYPE_MESSAGE)
                                    .setLabel(FieldDescriptorProto.Label.LABEL_REPEATED)
                                    .setTypeName(".view.Plain.ByNameEntry")))
                    .addMessageType(DescriptorProto.newBuilder()
                            .setName("Res")
                            .addField(field("name", 1, FieldDescriptorProto.Type.TYPE_STRING)))
                    .addMessageType(DescriptorProto.newBuilder()
                            .setName("Paged")
                            .addField(field("page_info", 1, FieldDescriptorProto.Type.TYPE_MESSAGE)
                                    .setTypeName(".view.Res")))
                    .addService(ServiceDescriptorProto.newBuilder()
                            .setName("Things")
                            .addMethod(method("Direct", ".view.Res", "/v1/direct"))
                            .addMethod(method("Paged", ".view.Paged", "/v1/paged"))
                            .addMethod(
                                    method("Stream", ".view.Res", "/v1/stream").setServerStreaming(true))
                            .addMethod(method("ByUser", ".view.Res", "/v1/users/{user_id}"))
                            .addMethod(method("ByTag", ".view.Res", "/v1/tags/{tags}"))
                            .addMethod(method("ByScope", ".view.Res", "/v1/scopes/{scope}"))
                            .addMethod(method("WithAny", ".view.Res", "/v1/any").setInputType(".view.Req")))
                    .build();
            return FileDescriptor.buildFrom(proto, new FileDescriptor[] {
                AnnotationsProto.getDescriptor(),
                WrappersProto.getDescriptor(),
                AnyProto.getDescriptor(),
                FieldMaskProto.getDescriptor()
            });
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static Path writeDescriptorSet() {
        try {
            Path path = Files.createTempFile("view-things", ".pb");
            FileDescriptorSet set = FileDescriptorSet.newBuilder()
                    .addFile(DescriptorProtos.getDescriptor().toProto())
                    .addFile(HttpProto.getDescriptor().toProto())
                    .addFile(AnnotationsProto.getDescriptor().toProto())
                    .addFile(WrappersProto.getDescriptor().toProto())
                    .addFile(AnyProto.getDescriptor().toProto())
                    .addFile(FieldMaskProto.getDescriptor().toProto())
                    .addFile(FILE.toProto())
                    .build();
            Files.write(path, set.toByteArray());
            return path;
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    private static Server startBackend() {
        ServerServiceDefinition service = ServerServiceDefinition.builder("view.Things")
                .addMethod(rpc("Direct", MethodType.UNARY, REQUEST, RESPONSE), unary(RESPONSE))
                .addMethod(rpc("Paged", MethodType.UNARY, REQUEST, PAGED), unary(PAGED))
                .addMethod(rpc("Stream", MethodType.SERVER_STREAMING, REQUEST, RESPONSE), serverStream())
                .addMethod(rpc("ByUser", MethodType.UNARY, REQUEST, RESPONSE), unary(RESPONSE))
                .addMethod(rpc("ByTag", MethodType.UNARY, REQUEST, RESPONSE), unary(RESPONSE))
                .addMethod(rpc("ByScope", MethodType.UNARY, REQUEST, RESPONSE), unary(RESPONSE))
                .addMethod(rpc("WithAny", MethodType.UNARY, WITH_ANY, RESPONSE), unary(RESPONSE))
                .build();
        try {
            return ServerBuilder.forPort(0).addService(service).build().start();
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    private static io.grpc.MethodDescriptor<DynamicMessage, DynamicMessage> rpc(
            String name, MethodType type, Descriptor input, Descriptor output) {
        return io.grpc.MethodDescriptor.<DynamicMessage, DynamicMessage>newBuilder()
                .setType(type)
                .setFullMethodName("view.Things/" + name)
                .setRequestMarshaller(DynamicMessageMarshaller.forDescriptor(input))
                .setResponseMarshaller(DynamicMessageMarshaller.forDescriptor(output))
                .build();
    }

    private static void reply(StreamObserver<DynamicMessage> observer, Descriptor output) {
        observer.onNext(DynamicMessage.getDefaultInstance(output));
        observer.onCompleted();
    }

    private static ServerCallHandler<DynamicMessage, DynamicMessage> unary(Descriptor output) {
        return ServerCalls.asyncUnaryCall((request, observer) -> {
            RECEIVED.add(request);
            reply(observer, output);
        });
    }

    private static ServerCallHandler<DynamicMessage, DynamicMessage> serverStream() {
        return ServerCalls.asyncServerStreamingCall((request, observer) -> {
            RECEIVED.add(request);
            reply(observer, RESPONSE);
        });
    }
}
