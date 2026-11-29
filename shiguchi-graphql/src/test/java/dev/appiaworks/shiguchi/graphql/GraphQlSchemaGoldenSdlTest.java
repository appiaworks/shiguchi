package dev.appiaworks.shiguchi.graphql;

import static dev.appiaworks.shiguchi.graphql.SdlFixture.enumField;
import static dev.appiaworks.shiguchi.graphql.SdlFixture.enumType;
import static dev.appiaworks.shiguchi.graphql.SdlFixture.field;
import static dev.appiaworks.shiguchi.graphql.SdlFixture.message;
import static dev.appiaworks.shiguchi.graphql.SdlFixture.messageType;
import static dev.appiaworks.shiguchi.graphql.SdlFixture.method;
import static dev.appiaworks.shiguchi.graphql.SdlFixture.repeated;
import static dev.appiaworks.shiguchi.graphql.SdlFixture.serviceProto;
import static dev.appiaworks.shiguchi.graphql.SdlFixture.string;
import static dev.appiaworks.shiguchi.graphql.SdlFixture.withRule;
import static org.assertj.core.api.Assertions.assertThat;

import com.google.protobuf.DescriptorProtos.FieldDescriptorProto;
import com.google.protobuf.DescriptorProtos.FileDescriptorProto;
import com.google.protobuf.DescriptorProtos.MessageOptions;
import com.google.protobuf.Descriptors.FileDescriptor;
import com.google.protobuf.TimestampProto;
import dev.appiaworks.shiguchi.config.GatewayProperties;
import dev.appiaworks.shiguchi.graphql.SdlFixture.Route;
import dev.appiaworks.shiguchi.proto.FieldRule;
import dev.appiaworks.shiguchi.proto.GraphQlProto;
import dev.appiaworks.shiguchi.proto.TypeRule;
import dev.appiaworks.shiguchi.routing.GrpcRouteRegistry;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * Freezes the SDL of a schema that touches every type-naming path (object, nested and mutation
 * inputs, enum, relay connection and edge, federation keys, a relationship companion field), so a
 * change to how types are named cannot silently alter a schema that configures nothing.
 *
 * <p>Regenerate a golden file deliberately with {@code SHIGUCHI_GOLDEN_UPDATE=true}.
 */
class GraphQlSchemaGoldenSdlTest {

    static final FileDescriptor SHOP = buildShop();

    @Test
    @DisplayName("GIVEN no naming configuration and federation on WHEN building the SDL SHOULD match the golden schema")
    void GIVEN_noNamingConfigFederationOn_WHEN_buildingSdl_SHOULD_matchGolden() throws IOException {
        GatewayProperties properties = new GatewayProperties();
        properties.getGraphql().getFederation().setEnabled(true);

        assertGolden(sdl(properties), "golden/shop-federation.graphqls");
    }

    @Test
    @DisplayName(
            "GIVEN no naming configuration and federation off WHEN building the SDL SHOULD match the golden schema")
    void GIVEN_noNamingConfigFederationOff_WHEN_buildingSdl_SHOULD_matchGolden() throws IOException {
        assertGolden(sdl(new GatewayProperties()), "golden/shop.graphqls");
    }

    static String sdl(GatewayProperties properties) {
        GrpcRouteRegistry registry = new GrpcRouteRegistry();
        SdlFixture.register(
                registry,
                SdlFixture.service("shop"),
                SHOP,
                List.of(
                        Route.query("ListItems", "listItems"),
                        Route.query("GetItem", "item"),
                        Route.query("SearchItems", "searchItems"),
                        Route.query("GetOwner", "owner"),
                        Route.mutation("CreateItem", "createItem")));
        return SdlFixture.builder(registry, properties).getGeneratedSdl();
    }

    private static void assertGolden(String actual, String resource) throws IOException {
        if ("true".equals(System.getenv("SHIGUCHI_GOLDEN_UPDATE"))) {
            Path target = Path.of("src/test/resources", resource);
            Files.createDirectories(target.getParent());
            Files.writeString(target, actual, StandardCharsets.UTF_8);
        }
        try (InputStream in = GraphQlSchemaGoldenSdlTest.class.getClassLoader().getResourceAsStream(resource)) {
            assertThat(in).as("golden file " + resource).isNotNull();
            String expected = new String(in.readAllBytes(), StandardCharsets.UTF_8).replace("\r\n", "\n");
            assertThat(stable(actual)).isEqualTo(stable(expected));
        }
    }

    /**
     * Drops the scalars that follow the process-wide {@code ProtoJsonMapping} (google.type mapping,
     * custom codecs), which other tests in the same JVM may have switched on.
     */
    private static String stable(String sdl) {
        return sdl.lines()
                .filter(l -> !l.startsWith("scalar ") || BASE_SCALARS.contains(l))
                .collect(java.util.stream.Collectors.joining("\n"));
    }

    private static final java.util.Set<String> BASE_SCALARS =
            java.util.Set.of("scalar JSON", "scalar DateTime", "scalar Void", "scalar _FieldSet");

    private static FileDescriptor buildShop() {
        FileDescriptorProto proto = FileDescriptorProto.newBuilder()
                .setName("shop/v1/shop.proto")
                .setSyntax("proto3")
                .setPackage("shop.v1")
                .addDependency("shiguchi/graphql.proto")
                .addDependency("google/protobuf/timestamp.proto")
                .addEnumType(enumType("Status", "STATUS_UNSPECIFIED", "ACTIVE", "RETIRED"))
                .addMessageType(messageType(
                        "PageInfo",
                        string("next_page_token", 1),
                        field("total_count", 2, FieldDescriptorProto.Type.TYPE_INT32)))
                .addMessageType(messageType(
                        "Dimensions",
                        field("width", 1, FieldDescriptorProto.Type.TYPE_DOUBLE),
                        field("height", 2, FieldDescriptorProto.Type.TYPE_DOUBLE)))
                .addMessageType(messageType(
                                "Item",
                                withRule(
                                        string("id", 1),
                                        FieldRule.newBuilder().setBatchKey(true).build()),
                                string("name", 2),
                                enumField("status", 3, ".shop.v1.Status"),
                                message("dims", 4, ".shop.v1.Dimensions"),
                                withRule(
                                        string("owner_id", 5),
                                        FieldRule.newBuilder()
                                                .addResolvesType("Owner")
                                                .build()),
                                message("created", 6, ".google.protobuf.Timestamp"),
                                repeated(string("tags", 7)))
                        .setOptions(MessageOptions.newBuilder()
                                .setExtension(
                                        GraphQlProto.type,
                                        TypeRule.newBuilder()
                                                .addKeys("id")
                                                .setDescription("A thing on sale")
                                                .build())))
                .addMessageType(messageType(
                        "Owner",
                        withRule(
                                string("id", 1),
                                FieldRule.newBuilder().setBatchKey(true).build()),
                        string("name", 2)))
                .addMessageType(
                        messageType("ListItemsRequest", field("limit", 1, FieldDescriptorProto.Type.TYPE_INT32)))
                .addMessageType(messageType(
                        "ListItemsResponse",
                        repeated(message("items", 1, ".shop.v1.Item")),
                        message("page_info", 2, ".shop.v1.PageInfo")))
                .addMessageType(messageType("GetItemRequest", string("id", 1)))
                .addMessageType(
                        messageType("SearchItemsRequest", string("q", 1), message("near", 2, ".shop.v1.Dimensions")))
                .addMessageType(messageType("SearchItemsResponse", repeated(message("items", 1, ".shop.v1.Item"))))
                .addMessageType(messageType("GetOwnerRequest", string("id", 1)))
                .addMessageType(messageType(
                        "CreateItemRequest",
                        string("name", 1),
                        message("dims", 2, ".shop.v1.Dimensions"),
                        enumField("status", 3, ".shop.v1.Status")))
                .addService(serviceProto(
                        "ShopService",
                        method("ListItems", ".shop.v1.ListItemsRequest", ".shop.v1.ListItemsResponse"),
                        method("GetItem", ".shop.v1.GetItemRequest", ".shop.v1.Item"),
                        method("SearchItems", ".shop.v1.SearchItemsRequest", ".shop.v1.SearchItemsResponse"),
                        method("GetOwner", ".shop.v1.GetOwnerRequest", ".shop.v1.Owner"),
                        method("CreateItem", ".shop.v1.CreateItemRequest", ".shop.v1.Item")))
                .build();
        return SdlFixture.build(proto, GraphQlProto.getDescriptor(), TimestampProto.getDescriptor());
    }
}
