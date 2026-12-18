package dev.appiaworks.shiguchi.rest;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.google.protobuf.DescriptorProtos.DescriptorProto;
import com.google.protobuf.DescriptorProtos.FieldDescriptorProto;
import com.google.protobuf.DescriptorProtos.FileDescriptorProto;
import com.google.protobuf.Descriptors.Descriptor;
import com.google.protobuf.Descriptors.FileDescriptor;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

@DisplayName("CsvRestBodyCodec")
class CsvRestBodyCodecTest {

    private static final Descriptor ITEM = item();
    private final CsvRestBodyCodec codec = new CsvRestBodyCodec(true);

    private static Descriptor item() {
        try {
            FileDescriptorProto proto = FileDescriptorProto.newBuilder()
                    .setName("csvcodec/item.proto")
                    .setSyntax("proto3")
                    .setPackage("csvcodec")
                    .addMessageType(DescriptorProto.newBuilder()
                            .setName("Item")
                            .addField(field("id", 1))
                            .addField(field("payload", 2)))
                    .build();
            return FileDescriptor.buildFrom(proto, new FileDescriptor[0]).findMessageTypeByName("Item");
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static FieldDescriptorProto.Builder field(String name, int number) {
        return FieldDescriptorProto.newBuilder()
                .setName(name)
                .setNumber(number)
                .setType(FieldDescriptorProto.Type.TYPE_STRING)
                .setLabel(FieldDescriptorProto.Label.LABEL_OPTIONAL);
    }

    private static String text(byte[] b) {
        return new String(b, StandardCharsets.UTF_8);
    }

    @Test
    @DisplayName("GIVEN the codec WHEN asked for its media type SHOULD answer text/csv")
    void given_codec_when_mediaType_should_beTextCsv() {
        assertThat(codec.mediaType()).isEqualTo("text/csv");
        assertThat(codec.supports("TEXT/CSV")).isTrue();
        assertThat(codec.supports("application/json")).isFalse();
    }

    @Test
    @DisplayName("GIVEN a CSV request body WHEN decoded SHOULD refuse with IllegalArgumentException")
    void given_csvBody_when_decoded_should_refuse() {
        assertThatThrownBy(() -> codec.decode(new byte[0], ITEM))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("response format");
    }

    @Test
    @DisplayName("GIVEN fields and header=absent options WHEN encoded SHOULD apply both")
    void given_options_when_encoded_should_applyBoth() {
        byte[] out = codec.encode(
                Map.of("id", "1", "payload", "a,b"), ITEM, Map.of("fields", "payload,id", "header", "absent"));

        assertThat(text(out)).isEqualTo("\"a,b\",1\r\n");
    }

    @Test
    @DisplayName("GIVEN header=maybe WHEN encoded SHOULD fail with IllegalArgumentException")
    void given_badHeaderOption_when_encoded_should_fail() {
        assertThatThrownBy(() -> codec.encode(Map.of("id", "1"), ITEM, Map.of("header", "maybe")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("header");
    }

    @Test
    @DisplayName("GIVEN a stream encoder WHEN used SHOULD give the header as preamble and one row per item")
    void given_streamEncoder_when_used_should_giveHeaderThenRows() {
        RestBodyCodec.StreamEncoder enc = codec.streamEncoder(ITEM, Map.of());

        assertThat(text(enc.preamble())).isEqualTo("id,payload\r\n");
        assertThat(text(enc.item(Map.of("id", "7", "payload", "x")))).isEqualTo("7,x\r\n");
    }

    @Test
    @DisplayName("GIVEN a formula-like string and the guard on or off WHEN encoded SHOULD prefix it only when on")
    void given_formulaCell_when_encoded_should_prefixOnlyWhenGuardOn() {
        Map<String, Object> row = Map.of("id", "1", "payload", "=SUM(A1)");

        assertThat(text(new CsvRestBodyCodec(true).encode(row, ITEM))).contains("'=SUM(A1)");
        assertThat(text(new CsvRestBodyCodec(false).encode(row, ITEM))).contains(",=SUM(A1)");
    }

    /** A list message: {@code repeated Item items = 1}. */
    private static Descriptor list(String itemField) {
        try {
            FileDescriptorProto proto = FileDescriptorProto.newBuilder()
                    .setName("csvcodec/list.proto")
                    .setSyntax("proto3")
                    .setPackage("csvcodec")
                    .addMessageType(DescriptorProto.newBuilder().setName("Row").addField(field(itemField, 1)))
                    .addMessageType(DescriptorProto.newBuilder()
                            .setName("Rows")
                            .addField(FieldDescriptorProto.newBuilder()
                                    .setName("items")
                                    .setNumber(1)
                                    .setType(FieldDescriptorProto.Type.TYPE_MESSAGE)
                                    .setTypeName(".csvcodec.Row")
                                    .setLabel(FieldDescriptorProto.Label.LABEL_REPEATED)))
                    .build();
            return FileDescriptor.buildFrom(proto, new FileDescriptor[0]).findMessageTypeByName("Rows");
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    @Test
    @DisplayName("GIVEN one type WHEN encoded with different options in turn SHOULD shape each response by its own")
    void given_oneType_when_encodedWithDifferentOptions_should_followEachCall() {
        Map<String, Object> row = Map.of("id", "1", "payload", "x");

        for (int call = 0; call < 2; call++) {
            assertThat(text(codec.encode(row, ITEM))).isEqualTo("id,payload\r\n1,x\r\n");
            assertThat(text(codec.encode(row, ITEM, Map.of("fields", "payload"))))
                    .isEqualTo("payload\r\nx\r\n");
            assertThat(text(codec.encode(row, ITEM, Map.of("fields", "id")))).isEqualTo("id\r\n1\r\n");
            assertThat(text(codec.encode(row, ITEM, Map.of("header", "absent"))))
                    .isEqualTo("1,x\r\n");
        }
    }

    @Test
    @DisplayName("GIVEN a list type WHEN encoded as a response and as a stream item SHOULD keep the two layouts apart")
    void given_listType_when_encodedAndStreamed_should_keepLayoutsApart() {
        Descriptor rows = list("id");
        Map<String, Object> response = Map.of("items", List.of(Map.of("id", "1"), Map.of("id", "2")));

        for (int call = 0; call < 2; call++) {
            assertThat(text(codec.encode(response, rows))).isEqualTo("id\r\n1\r\n2\r\n");
            // A streamed item is itself the row: the repeated message expands under its own name.
            assertThat(text(codec.streamEncoder(rows, Map.of()).preamble())).isEqualTo("items.id\r\n");
        }
    }

    @Test
    @DisplayName("GIVEN two types of the same name WHEN encoded by one codec SHOULD give each its own columns")
    void given_sameNamedTypes_when_encoded_should_useEachDescriptor() {
        Descriptor before = list("id");
        Descriptor after = list("name");
        Map<String, Object> response = Map.of("items", List.of(Map.of("id", "1", "name", "n")));

        assertThat(text(codec.encode(response, before))).isEqualTo("id\r\n1\r\n");
        assertThat(text(codec.encode(response, after))).isEqualTo("name\r\nn\r\n");
    }

    @Test
    @DisplayName("GIVEN an unknown field WHEN encoded twice SHOULD fail both times")
    void given_unknownField_when_encodedTwice_should_failBothTimes() {
        for (int call = 0; call < 2; call++) {
            assertThatThrownBy(() -> codec.encode(Map.of("id", "1"), ITEM, Map.of("fields", "nope")))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("nope");
        }
    }

    @Test
    @DisplayName("GIVEN more columns named than the codec keeps a layout for WHEN encoded SHOULD still apply them")
    void given_veryLongMask_when_encoded_should_applyIt() {
        String mask = String.join(",", Collections.nCopies(65, "id"));

        byte[] out = codec.encode(Map.of("id", "1"), ITEM, Map.of("fields", mask, "header", "absent"));

        assertThat(text(out)).isEqualTo(String.join(",", Collections.nCopies(65, "1")) + "\r\n");
    }
}
