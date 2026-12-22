package dev.appiaworks.shiguchi.graphql;

import static org.assertj.core.api.Assertions.assertThat;

import com.google.protobuf.DescriptorProtos.DescriptorProto;
import com.google.protobuf.DescriptorProtos.FieldDescriptorProto;
import com.google.protobuf.DescriptorProtos.FieldDescriptorProto.Label;
import com.google.protobuf.DescriptorProtos.FieldDescriptorProto.Type;
import com.google.protobuf.DescriptorProtos.FileDescriptorProto;
import com.google.protobuf.DescriptorProtos.MessageOptions;
import com.google.protobuf.Descriptors.Descriptor;
import com.google.protobuf.Descriptors.FileDescriptor;
import com.google.protobuf.DynamicMessage;
import com.google.protobuf.util.JsonFormat;
import java.io.InputStream;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

/**
 * Proto {@code map<K,V>} fields are a list of {@code {key,value}} entries in GraphQL and a JSON object
 * on the wire. The fixture: Job { name; map<string,string> tags; map<string,Limit> limits; Body body }
 * with Body.tasks[].os.environment a map nested three messages deep.
 */
class ProtoMapFieldConverterTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Descriptor JOB = buildJob();

    @Test
    @DisplayName("GIVEN entry lists at every depth WHEN converting a request SHOULD they become maps")
    void GIVEN_entryLists_WHEN_convertingRequest_SHOULD_becomeMaps() throws Exception {
        Object out = ProtoMapFieldConverter.entriesToMaps(fixture("write-entries.json"), JOB);

        assertThat(out).isEqualTo(fixture("write-expected.json"));
    }

    @Test
    @DisplayName("GIVEN the converted request WHEN parsed into the proto SHOULD the maps be populated, not empty")
    void GIVEN_convertedRequest_WHEN_parsed_SHOULD_mapsPopulated() throws Exception {
        Object out = ProtoMapFieldConverter.entriesToMaps(fixture("write-entries.json"), JOB);
        DynamicMessage.Builder b = DynamicMessage.newBuilder(JOB);
        JsonFormat.parser().merge(JSON.writeValueAsString(out), b);

        assertThat(b.getRepeatedFieldCount(JOB.findFieldByName("tags"))).isEqualTo(2);
        assertThat(b.getRepeatedFieldCount(JOB.findFieldByName("limits"))).isEqualTo(1);
    }

    @Test
    @DisplayName("GIVEN proto JSON with maps at every depth WHEN converting a response SHOULD they become entry lists")
    void GIVEN_protoJsonMaps_WHEN_convertingResponse_SHOULD_becomeEntryLists() throws Exception {
        Object out = ProtoMapFieldConverter.mapsToEntries(fixture("write-expected.json"), JOB);

        assertThat(out).isEqualTo(fixture("write-entries.json"));
    }

    @Test
    @DisplayName("GIVEN a list of messages containing maps WHEN converting a response SHOULD each item is converted")
    void GIVEN_listOfMessages_WHEN_convertingResponse_SHOULD_convertEachItem() {
        Map<String, Object> task = Map.of("os", Map.of("environment", Map.of("A", "1")));
        Object out = ProtoMapFieldConverter.mapsToEntries(Map.of("body", Map.of("tasks", List.of(task, task))), JOB);

        assertThat(out)
                .isEqualTo(Map.of(
                        "body",
                        Map.of(
                                "tasks",
                                List.of(
                                        Map.of("os", Map.of("environment", List.of(Map.of("key", "A", "value", "1")))),
                                        Map.of(
                                                "os",
                                                Map.of("environment", List.of(Map.of("key", "A", "value", "1"))))))));
    }

    @Test
    @DisplayName("GIVEN a null or unknown field WHEN converting SHOULD it passes through untouched")
    void GIVEN_nullAndUnknownFields_WHEN_converting_SHOULD_passThrough() {
        Map<String, Object> in = new java.util.HashMap<>();
        in.put("tags", null);
        in.put("mystery", List.of("x"));

        assertThat(ProtoMapFieldConverter.entriesToMaps(in, JOB)).isEqualTo(in);
        assertThat(ProtoMapFieldConverter.mapsToEntries(in, JOB)).isEqualTo(in);
    }

    private static Object fixture(String name) throws Exception {
        try (InputStream in = ProtoMapFieldConverterTest.class.getResourceAsStream("/map-fields/" + name)) {
            return JSON.readValue(in, new TypeReference<Map<String, Object>>() {});
        }
    }

    private static FieldDescriptorProto.Builder f(String name, int n, Type t, Label l) {
        return FieldDescriptorProto.newBuilder()
                .setName(name)
                .setNumber(n)
                .setType(t)
                .setLabel(l);
    }

    private static DescriptorProto entry(String name, Type valueType, String valueTypeName) {
        FieldDescriptorProto.Builder v = f("value", 2, valueType, Label.LABEL_OPTIONAL);
        if (valueTypeName != null) v.setTypeName(valueTypeName);
        return DescriptorProto.newBuilder()
                .setName(name)
                .addField(f("key", 1, Type.TYPE_STRING, Label.LABEL_OPTIONAL))
                .addField(v)
                .setOptions(MessageOptions.newBuilder().setMapEntry(true))
                .build();
    }

    private static Descriptor buildJob() {
        DescriptorProto os = DescriptorProto.newBuilder()
                .setName("Os")
                .addNestedType(entry("EnvironmentEntry", Type.TYPE_STRING, null))
                .addField(f("environment", 1, Type.TYPE_MESSAGE, Label.LABEL_REPEATED)
                        .setTypeName(".t.Os.EnvironmentEntry"))
                .build();
        DescriptorProto task = DescriptorProto.newBuilder()
                .setName("Task")
                .addField(f("os", 1, Type.TYPE_MESSAGE, Label.LABEL_OPTIONAL).setTypeName(".t.Os"))
                .build();
        DescriptorProto body = DescriptorProto.newBuilder()
                .setName("Body")
                .addField(f("tasks", 1, Type.TYPE_MESSAGE, Label.LABEL_REPEATED).setTypeName(".t.Task"))
                .build();
        DescriptorProto limit = DescriptorProto.newBuilder()
                .setName("Limit")
                .addNestedType(entry("LabelsEntry", Type.TYPE_STRING, null))
                .addField(f("max", 1, Type.TYPE_INT32, Label.LABEL_OPTIONAL))
                .addField(
                        f("labels", 2, Type.TYPE_MESSAGE, Label.LABEL_REPEATED).setTypeName(".t.Limit.LabelsEntry"))
                .build();
        DescriptorProto job = DescriptorProto.newBuilder()
                .setName("Job")
                .addNestedType(entry("TagsEntry", Type.TYPE_STRING, null))
                .addNestedType(entry("LimitsEntry", Type.TYPE_MESSAGE, ".t.Limit"))
                .addField(f("name", 1, Type.TYPE_STRING, Label.LABEL_OPTIONAL))
                .addField(f("tags", 2, Type.TYPE_MESSAGE, Label.LABEL_REPEATED).setTypeName(".t.Job.TagsEntry"))
                .addField(
                        f("limits", 3, Type.TYPE_MESSAGE, Label.LABEL_REPEATED).setTypeName(".t.Job.LimitsEntry"))
                .addField(f("body", 4, Type.TYPE_MESSAGE, Label.LABEL_OPTIONAL).setTypeName(".t.Body"))
                .build();
        try {
            FileDescriptor fd = FileDescriptor.buildFrom(
                    FileDescriptorProto.newBuilder()
                            .setName("t.proto")
                            .setPackage("t")
                            .setSyntax("proto3")
                            .addMessageType(os)
                            .addMessageType(task)
                            .addMessageType(body)
                            .addMessageType(limit)
                            .addMessageType(job)
                            .build(),
                    new FileDescriptor[0]);
            return fd.findMessageTypeByName("Job");
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
