package dev.appiaworks.shiguchi.rest;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.google.protobuf.DescriptorProtos.DescriptorProto;
import com.google.protobuf.DescriptorProtos.FieldDescriptorProto;
import com.google.protobuf.DescriptorProtos.FileDescriptorProto;
import com.google.protobuf.Descriptors.Descriptor;
import com.google.protobuf.Descriptors.FileDescriptor;
import java.nio.charset.StandardCharsets;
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
}
