package dev.appiaworks.protobuf.extras;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.google.protobuf.DescriptorProtos.DescriptorProto;
import com.google.protobuf.DescriptorProtos.FieldDescriptorProto;
import com.google.protobuf.DescriptorProtos.FieldDescriptorProto.Label;
import com.google.protobuf.DescriptorProtos.FieldDescriptorProto.Type;
import com.google.protobuf.DescriptorProtos.FileDescriptorProto;
import com.google.protobuf.Descriptors.Descriptor;
import com.google.protobuf.Descriptors.FileDescriptor;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class ProtoCsvTest {

    static Descriptor order;
    static Descriptor list;
    static Descriptor twoLists;

    private static FieldDescriptorProto f(String name, int n, Type t, String typeName, boolean repeated) {
        var b = FieldDescriptorProto.newBuilder()
                .setName(name)
                .setNumber(n)
                .setType(t)
                .setLabel(repeated ? Label.LABEL_REPEATED : Label.LABEL_OPTIONAL);
        if (typeName != null) b.setTypeName(typeName);
        return b.build();
    }

    @BeforeAll
    static void descriptors() throws Exception {
        FileDescriptorProto file = FileDescriptorProto.newBuilder()
                .setName("csv_test.proto")
                .setPackage("t")
                .setSyntax("proto3")
                .addMessageType(DescriptorProto.newBuilder()
                        .setName("Address")
                        .addField(f("city", 1, Type.TYPE_STRING, null, false)))
                .addMessageType(DescriptorProto.newBuilder()
                        .setName("Customer")
                        .addField(f("full_name", 1, Type.TYPE_STRING, null, false))
                        .addField(f("address", 2, Type.TYPE_MESSAGE, ".t.Address", false)))
                .addMessageType(DescriptorProto.newBuilder()
                        .setName("Line")
                        .addField(f("sku", 1, Type.TYPE_STRING, null, false))
                        .addField(f("qty", 2, Type.TYPE_INT32, null, false)))
                .addMessageType(DescriptorProto.newBuilder()
                        .setName("Order")
                        .addField(f("id", 1, Type.TYPE_STRING, null, false))
                        .addField(f("customer", 2, Type.TYPE_MESSAGE, ".t.Customer", false))
                        .addField(f("lines", 3, Type.TYPE_MESSAGE, ".t.Line", true))
                        .addField(f("note", 4, Type.TYPE_STRING, null, false))
                        .addField(f("tags", 5, Type.TYPE_STRING, null, true))
                        .addField(f("total", 6, Type.TYPE_INT64, null, false)))
                .addMessageType(DescriptorProto.newBuilder()
                        .setName("ListOrdersResponse")
                        .addField(f("orders", 1, Type.TYPE_MESSAGE, ".t.Order", true))
                        .addField(f("next_page_token", 2, Type.TYPE_STRING, null, false)))
                .addMessageType(DescriptorProto.newBuilder()
                        .setName("Two")
                        .addField(f("orders", 1, Type.TYPE_MESSAGE, ".t.Order", true))
                        .addField(f("lines", 2, Type.TYPE_MESSAGE, ".t.Line", true)))
                .build();
        FileDescriptor fd = FileDescriptor.buildFrom(file, new FileDescriptor[0]);
        order = fd.findMessageTypeByName("Order");
        list = fd.findMessageTypeByName("ListOrdersResponse");
        twoLists = fd.findMessageTypeByName("Two");
    }

    private static String text(byte[] b) {
        return new String(b, StandardCharsets.UTF_8);
    }

    private static Map<String, Object> order(String id, String note, List<Map<String, Object>> lines) {
        return Map.of(
                "id",
                id,
                "customer",
                Map.of("fullName", "Ada", "address", Map.of("city", "Paris")),
                "lines",
                lines,
                "note",
                note,
                "tags",
                List.of("a", "b"),
                "total",
                "12");
    }

    @Test
    @DisplayName("GIVEN a message WHEN columns are derived THEN nested fields are dotted and the list expands")
    void columns() {
        assertThat(ProtoCsv.of(order, null).columns())
                .containsExactly(
                        "id",
                        "customer.fullName",
                        "customer.address.city",
                        "note",
                        "tags",
                        "total",
                        "lines.sku",
                        "lines.qty");
    }

    @Test
    @DisplayName("GIVEN an order with two lines WHEN written THEN one row per line repeats the parent columns")
    void expandsLines() {
        var lines = List.<Map<String, Object>>of(Map.of("sku", "X1", "qty", 2), Map.of("sku", "X2", "qty", 5));
        String csv = text(ProtoCsv.of(order, null).write(order("o1", "hi", lines)));
        assertThat(csv)
                .isEqualTo("id,customer.fullName,customer.address.city,note,tags,total,lines.sku,lines.qty\r\n"
                        + "o1,Ada,Paris,hi,a|b,12,X1,2\r\n"
                        + "o1,Ada,Paris,hi,a|b,12,X2,5\r\n");
    }

    @Test
    @DisplayName("GIVEN an order with no lines WHEN written THEN the parent row stays with empty cells")
    void leftJoin() {
        String csv = text(ProtoCsv.of(order, null).rows(order("o1", "hi", List.of())));
        assertThat(csv).isEqualTo("o1,Ada,Paris,hi,a|b,12,,\r\n");
    }

    @Test
    @DisplayName("GIVEN a list response with one repeated field WHEN written THEN its elements are the rows")
    void listResponse() {
        var body = Map.<String, Object>of(
                "orders", List.of(order("o1", "x", List.of()), order("o2", "y", List.of())), "nextPageToken", "tok");
        var csv = ProtoCsv.of(list, ProtoCsv.Options.DEFAULT.withFields(List.of("id", "customer.full_name")));
        assertThat(text(csv.write(body))).isEqualTo("id,customer.fullName\r\no1,Ada\r\no2,Ada\r\n");
    }

    @Test
    @DisplayName("GIVEN a mask naming a message WHEN columns are derived THEN every leaf under it is selected")
    void maskOnMessage() {
        assertThat(ProtoCsv.of(order, ProtoCsv.Options.DEFAULT.withFields(List.of("customer", "id")))
                        .columns())
                .containsExactly("customer.fullName", "customer.address.city", "id");
    }

    @Test
    @DisplayName(
            "GIVEN a mask written against the whole response WHEN columns are derived THEN the rows field prefix is accepted")
    void maskWithRowsPrefix() {
        assertThat(ProtoCsv.of(list, ProtoCsv.Options.DEFAULT.withFields(List.of("orders.id", "orders.note")))
                        .columns())
                .containsExactly("id", "note");
    }

    @Test
    @DisplayName("GIVEN an unknown mask path WHEN built THEN it is rejected")
    void unknownPath() {
        assertThatThrownBy(() -> ProtoCsv.of(order, ProtoCsv.Options.DEFAULT.withFields(List.of("nope"))))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("nope");
    }

    @Test
    @DisplayName("GIVEN two repeated message fields and no rows option WHEN built THEN the message is one row")
    void ambiguousRows() {
        assertThat(ProtoCsv.of(twoLists, null).columns()).contains("orders.id").doesNotContain("lines.sku");
        assertThat(ProtoCsv.of(twoLists, ProtoCsv.Options.DEFAULT.withRows("lines"))
                        .columns())
                .containsExactly("sku", "qty");
    }

    @Test
    @DisplayName("GIVEN rows naming a non-repeated field WHEN built THEN it is rejected")
    void badRows() {
        assertThatThrownBy(() -> ProtoCsv.of(order, ProtoCsv.Options.DEFAULT.withRows("note")))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("GIVEN commas, quotes and line breaks WHEN written THEN cells are quoted per RFC 4180")
    void quoting() {
        var lines = List.<Map<String, Object>>of();
        String csv = text(ProtoCsv.of(
                        order,
                        ProtoCsv.Options.DEFAULT.withFields(List.of("note")).withHeader(false))
                .write(order("o1", "a,\"b\"\nc", lines)));
        assertThat(csv).isEqualTo("\"a,\"\"b\"\"\nc\"\r\n");
    }

    @Test
    @DisplayName(
            "GIVEN a text cell starting with = WHEN written THEN it is guarded, a number is not, and the guard can go")
    void formulaGuard() {
        var lines = List.<Map<String, Object>>of();
        var opts = ProtoCsv.Options.DEFAULT.withFields(List.of("note", "total")).withHeader(false);
        assertThat(text(ProtoCsv.of(order, opts).write(order("o", "=SUM(A1)", lines))))
                .isEqualTo("'=SUM(A1),12\r\n");
        assertThat(text(ProtoCsv.of(order, opts).write(order("o", "-1", lines))))
                .isEqualTo("'-1,12\r\n");
        assertThat(text(ProtoCsv.of(order, opts.withFormulaGuard(false)).write(order("o", "=SUM(A1)", lines))))
                .isEqualTo("=SUM(A1),12\r\n");
    }

    @Test
    @DisplayName("GIVEN header absent WHEN written THEN only rows come out")
    void noHeader() {
        var csv = ProtoCsv.of(order, ProtoCsv.Options.DEFAULT.withHeader(false).withFields(List.of("id")));
        assertThat(csv.header()).isEmpty();
        assertThat(text(csv.write(Map.of("id", "z")))).isEqualTo("z\r\n");
    }
}
