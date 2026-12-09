package dev.appiaworks.protobuf.extras;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.google.protobuf.Timestamp;
import dev.appiaworks.protobuf.extras.serde.JsonFactories;
import dev.appiaworks.protobuf.extras.serde.typed.TypedParity;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tools.jackson.core.JsonParser;
import tools.jackson.core.JsonToken;

class ProtoJsonParserReadTest {

    private static JsonParser parserOn(String json) {
        return JsonFactories.create().createParser(json);
    }

    @Test
    @DisplayName("GIVEN a parser before the value, WHEN parsed, SHOULD read the message like the String overload")
    void GIVEN_freshParser_WHEN_parsed_SHOULD_matchStringOverload() {
        String json = "{\"name\":\"a\",\"rank\":3,\"tags\":[\"x\"],\"on\":\"2026-12-08\"}";

        try (JsonParser parser = parserOn(json)) {
            TypedParity.Inner read = ProtoJson.defaults().parse(parser, TypedParity.Inner.getDefaultInstance());

            assertThat(read).isEqualTo(ProtoJson.defaults().parse(json, TypedParity.Inner.getDefaultInstance()));
            assertThat(parser.currentToken())
                    .as("left on the value's last token")
                    .isEqualTo(JsonToken.END_OBJECT);
        }
    }

    @Test
    @DisplayName("GIVEN a value inside a larger document, WHEN parsed, SHOULD leave the parser for the next sibling")
    void GIVEN_embeddedValue_WHEN_parsed_SHOULD_leaveParserOnLastToken() {
        try (JsonParser parser = parserOn("{\"a\":{\"name\":\"n\"},\"b\":1}")) {
            parser.nextToken();
            parser.nextToken();
            parser.nextToken();

            TypedParity.Inner read = ProtoJson.defaults().parse(parser, TypedParity.Inner.getDefaultInstance());

            assertThat(read.getName()).isEqualTo("n");
            assertThat(parser.nextToken()).isEqualTo(JsonToken.PROPERTY_NAME);
            assertThat(parser.currentName()).isEqualTo("b");
        }
    }

    @Test
    @DisplayName("GIVEN a single-value type, WHEN parsed from a parser, SHOULD read the scalar")
    void GIVEN_timestamp_WHEN_parsedFromParser_SHOULD_readScalar() {
        try (JsonParser parser = parserOn("\"2023-11-14T22:13:20Z\"")) {
            Timestamp ts = ProtoJson.defaults().parse(parser, Timestamp.getDefaultInstance());

            assertThat(ts.getSeconds()).isEqualTo(1_700_000_000L);
        }
    }

    @Test
    @DisplayName("GIVEN a value that does not fit, WHEN parsed from a parser, SHOULD throw ProtoJsonException")
    void GIVEN_badValue_WHEN_parsedFromParser_SHOULD_throwProtoJsonException() {
        try (JsonParser parser = parserOn("{\"rank\":\"nope\"}")) {
            assertThatThrownBy(() -> ProtoJson.defaults().parse(parser, TypedParity.Inner.getDefaultInstance()))
                    .isInstanceOf(ProtoJsonException.class);
        }
    }

    @Test
    @DisplayName("GIVEN an array where an object belongs, WHEN parsed from a parser, SHOULD throw ProtoJsonException")
    void GIVEN_array_WHEN_parsedFromParser_SHOULD_throwProtoJsonException() {
        try (JsonParser parser = parserOn("[1]")) {
            assertThatThrownBy(() -> ProtoJson.defaults().parse(parser, TypedParity.Inner.getDefaultInstance()))
                    .isInstanceOf(ProtoJsonException.class);
        }
    }
}
