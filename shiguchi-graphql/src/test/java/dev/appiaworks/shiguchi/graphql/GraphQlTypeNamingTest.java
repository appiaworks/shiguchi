package dev.appiaworks.shiguchi.graphql;

import static dev.appiaworks.shiguchi.graphql.SdlFixture.enumField;
import static dev.appiaworks.shiguchi.graphql.SdlFixture.enumType;
import static dev.appiaworks.shiguchi.graphql.SdlFixture.message;
import static dev.appiaworks.shiguchi.graphql.SdlFixture.messageType;
import static dev.appiaworks.shiguchi.graphql.SdlFixture.method;
import static dev.appiaworks.shiguchi.graphql.SdlFixture.serviceProto;
import static dev.appiaworks.shiguchi.graphql.SdlFixture.string;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.google.protobuf.DescriptorProtos.DescriptorProto;
import com.google.protobuf.DescriptorProtos.EnumDescriptorProto;
import com.google.protobuf.DescriptorProtos.EnumOptions;
import com.google.protobuf.DescriptorProtos.FileDescriptorProto;
import com.google.protobuf.DescriptorProtos.MessageOptions;
import com.google.protobuf.Descriptors.FileDescriptor;
import com.google.protobuf.TimestampProto;
import dev.appiaworks.shiguchi.config.GatewayProperties;
import dev.appiaworks.shiguchi.config.RelationshipConfig;
import dev.appiaworks.shiguchi.config.ServiceDefinition;
import dev.appiaworks.shiguchi.graphql.SdlFixture.Route;
import dev.appiaworks.shiguchi.proto.EnumTypeRule;
import dev.appiaworks.shiguchi.proto.FieldRule;
import dev.appiaworks.shiguchi.proto.GraphQlProto;
import dev.appiaworks.shiguchi.proto.TypeRule;
import dev.appiaworks.shiguchi.routing.GrpcRouteRegistry;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

/**
 * How proto types get their GraphQL names: collisions between same-named types of different
 * packages, {@code (shiguchi.type).name} / {@code (shiguchi.enum_type).name} renames and the
 * per-service {@code graphql-type-prefix}.
 */
class GraphQlTypeNamingTest {

    private final ListAppender<ILoggingEvent> logs = new ListAppender<>();
    private final Logger builderLogger = (Logger) LoggerFactory.getLogger(GraphQlSchemaBuilder.class);
    private final Logger namesLogger = (Logger) LoggerFactory.getLogger(GraphQlTypeNames.class);

    @BeforeEach
    void captureLogs() {
        logs.start();
        builderLogger.addAppender(logs);
        namesLogger.addAppender(logs);
    }

    @AfterEach
    void releaseLogs() {
        builderLogger.detachAppender(logs);
        namesLogger.detachAppender(logs);
    }

    // ------------------------------------------------------------------ collisions

    @Test
    @DisplayName(
            "GIVEN two services exposing same-named messages of different packages WHEN building SHOULD warn naming both full names and services")
    void GIVEN_sameNamedMessagesOfTwoPackages_WHEN_building_SHOULD_warnNamingBothFullNamesAndServices() {
        GatewayProperties properties = new GatewayProperties();
        GrpcRouteRegistry registry = twoInventories(properties, null, null);

        String sdl = SdlFixture.builder(registry, properties).getGeneratedSdl();

        assertThat(count(sdl, "type Item {")).isEqualTo(1);
        List<String> warnings = warnings("collision");
        assertThat(warnings).hasSize(1);
        assertThat(warnings.get(0))
                .contains("'Item'")
                .contains("alpha.v1.Item")
                .contains("beta.v1.Item")
                .contains("'alpha'")
                .contains("'beta'");
    }

    @Test
    @DisplayName("GIVEN a collision and fail-on-type-collision true WHEN building SHOULD throw listing every collision")
    void GIVEN_collisionAndFailFlag_WHEN_building_SHOULD_throwListingEveryCollision() {
        GatewayProperties properties = new GatewayProperties();
        properties.getGraphql().setFailOnTypeCollision(true);
        GrpcRouteRegistry registry = twoInventories(properties, null, null);
        registerGammaKind(registry);

        assertThatThrownBy(() -> SdlFixture.builder(registry, properties))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("2 GraphQL type name collision(s)")
                .hasMessageContaining("fail-on-type-collision")
                .hasMessageContaining("alpha.v1.Item")
                .hasMessageContaining("beta.v1.Item")
                .hasMessageContaining("alpha.v1.Kind")
                .hasMessageContaining("gamma.v1.Kind");
    }

    @Test
    @DisplayName(
            "GIVEN one type reached by two routes and a well-known type used twice WHEN building SHOULD report no collision")
    void GIVEN_sameDescriptorTwiceAndWellKnownTypes_WHEN_building_SHOULD_reportNoCollision() {
        GatewayProperties properties = new GatewayProperties();
        properties.getGraphql().setFailOnTypeCollision(true);
        GrpcRouteRegistry registry = new GrpcRouteRegistry();
        SdlFixture.register(
                registry,
                SdlFixture.service("alpha"),
                inventory("alpha.v1", null, null),
                List.of(Route.query("GetItem", "item"), Route.query("GetOther", "other")));
        SdlFixture.register(
                registry, SdlFixture.service("stamps"), stamps(), List.of(Route.query("GetStamp", "stamp")));

        String sdl = SdlFixture.builder(registry, properties).getGeneratedSdl();

        assertThat(sdl).contains("type Item {").contains("type Stamp {");
        assertThat(warnings("collision")).isEmpty();
    }

    @Test
    @DisplayName(
            "GIVEN a message and an enum of the same name in two packages WHEN building SHOULD report the collision")
    void GIVEN_messageAndEnumOfSameName_WHEN_building_SHOULD_reportCollision() {
        GatewayProperties properties = new GatewayProperties();
        GrpcRouteRegistry registry = new GrpcRouteRegistry();
        SdlFixture.register(
                registry,
                SdlFixture.service("alpha"),
                inventory("alpha.v1", null, null),
                List.of(Route.query("GetItem", "item")));
        registerGammaKind(registry);

        SdlFixture.builder(registry, properties);

        assertThat(warnings("collision"))
                .anySatisfy(w -> assertThat(w).contains("alpha.v1.Kind").contains("gamma.v1.Kind"));
    }

    // ------------------------------------------------------------------ renames

    @Test
    @DisplayName(
            "GIVEN (shiguchi.type).name on one of two same-named messages WHEN building SHOULD emit two distinct types")
    void GIVEN_typeNameOnOneOfTwo_WHEN_building_SHOULD_emitTwoDistinctTypes() {
        GatewayProperties properties = new GatewayProperties();
        properties.getGraphql().setFailOnTypeCollision(true);
        GrpcRouteRegistry registry = twoInventories(properties, "BetaItem", "BetaKind");

        String sdl = SdlFixture.builder(registry, properties).getGeneratedSdl();

        assertThat(sdl).contains("type Item {").contains("type BetaItem {");
        assertThat(sdl).contains("enum Kind {").contains("enum BetaKind {");
        assertThat(sdl).contains("kind: BetaKind");
        assertThat(sdl).containsPattern("betaItem\\([^)]*\\): BetaItem");
        assertThat(warnings("collision")).isEmpty();
    }

    @Test
    @DisplayName(
            "GIVEN a renamed message used as a mutation argument WHEN building SHOULD name its input <renamed>Input")
    void GIVEN_renamedMessageAsMutationArgument_WHEN_building_SHOULD_nameInputRenamedInput() {
        GatewayProperties properties = new GatewayProperties();
        GrpcRouteRegistry registry = new GrpcRouteRegistry();
        SdlFixture.register(
                registry,
                SdlFixture.service("beta"),
                inventory("beta.v1", "BetaItem", null),
                List.of(Route.mutation("SaveItem", "saveItem")));

        String sdl = SdlFixture.builder(registry, properties).getGeneratedSdl();

        assertThat(sdl).contains("input BetaItemInput {").doesNotContain("input ItemInput");
        assertThat(sdl).containsPattern("saveItem\\([^)]*BetaItemInput");
    }

    @Test
    @DisplayName("GIVEN (shiguchi.enum_type).name WHEN building SHOULD emit the enum under the new name")
    void GIVEN_enumTypeName_WHEN_building_SHOULD_emitEnumUnderNewName() {
        GatewayProperties properties = new GatewayProperties();
        GrpcRouteRegistry registry = new GrpcRouteRegistry();
        SdlFixture.register(
                registry,
                SdlFixture.service("alpha"),
                inventory("alpha.v1", null, "ItemKind"),
                List.of(Route.query("GetItem", "item")));

        String sdl = SdlFixture.builder(registry, properties).getGeneratedSdl();

        assertThat(sdl)
                .contains("enum ItemKind {")
                .doesNotContain("enum Kind {")
                .contains("kind: ItemKind");
    }

    @Test
    @DisplayName(
            "GIVEN a type name that is not a legal GraphQL name WHEN building SHOULD fail naming the option and type")
    void GIVEN_illegalTypeName_WHEN_building_SHOULD_failNamingOptionAndType() {
        GatewayProperties properties = new GatewayProperties();
        GrpcRouteRegistry registry = new GrpcRouteRegistry();
        SdlFixture.register(
                registry,
                SdlFixture.service("alpha"),
                inventory("alpha.v1", "Bad-Name", null),
                List.of(Route.query("GetItem", "item")));

        assertThatThrownBy(() -> SdlFixture.builder(registry, properties))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("(shiguchi.type).name")
                .hasMessageContaining("alpha.v1.Item")
                .hasMessageContaining("Bad-Name");
    }

    @Test
    @DisplayName(
            "GIVEN a YAML relationship keyed by the proto full name of a renamed type WHEN building SHOULD add the field to the renamed type")
    void GIVEN_yamlRelationshipByFullNameOfRenamedType_WHEN_building_SHOULD_addFieldToRenamedType() {
        GatewayProperties properties = new GatewayProperties();
        ServiceDefinition beta = SdlFixture.service("beta");
        RelationshipConfig rel = new RelationshipConfig();
        rel.setFrom("beta.v1.Item.owner_id");
        rel.setTo("beta.v1.Item");
        rel.setField("owner");
        beta.getRelationships().add(rel);
        properties.getServices().add(beta);
        GrpcRouteRegistry registry = new GrpcRouteRegistry();
        SdlFixture.register(
                registry, beta, inventory("beta.v1", "BetaItem", null), List.of(Route.query("GetItem", "item")));

        GraphQlSchemaBuilder builder = SdlFixture.builder(registry, properties);

        assertThat(builder.getGeneratedSdl()).containsPattern("type BetaItem \\{[^}]*owner: BetaItem");
        assertThat(builder.getRelationships()).singleElement().satisfies(r -> {
            assertThat(r.parentType()).isEqualTo("BetaItem");
            assertThat(r.loaderName()).isEqualTo("BetaItem");
        });
    }

    // ------------------------------------------------------------------ prefix

    @Test
    @DisplayName(
            "GIVEN graphql-type-prefix on a DYNAMIC proto service WHEN building SHOULD prefix its objects, inputs, enums, connections, keys and relationships")
    void GIVEN_prefixOnProtoService_WHEN_building_SHOULD_prefixEveryGeneratedName() {
        GatewayProperties properties = new GatewayProperties();
        properties.getGraphql().getFederation().setEnabled(true);
        ServiceDefinition shop = SdlFixture.service("shop");
        shop.setGraphqlTypePrefix("Shop");
        GrpcRouteRegistry registry = new GrpcRouteRegistry();
        SdlFixture.register(
                registry,
                shop,
                GraphQlSchemaGoldenSdlTest.SHOP,
                List.of(
                        Route.query("ListItems", "listItems"),
                        Route.query("GetItem", "item"),
                        Route.query("GetOwner", "owner"),
                        Route.mutation("CreateItem", "createItem")));

        GraphQlSchemaBuilder builder = SdlFixture.builder(registry, properties);
        String sdl = builder.getGeneratedSdl();

        assertThat(sdl)
                .contains("type ShopItem ")
                .contains("type ShopOwner ")
                .contains("type ShopDimensions ")
                .contains("enum ShopStatus {")
                .contains("input ShopCreateItemRequestInput {")
                .contains("type ShopListItemsConnection {")
                .contains("type ShopListItemsEdge {")
                .contains("node:   ShopItem!")
                .containsPattern("item\\([^)]*\\): ShopItem")
                .doesNotContain("type Item ")
                .doesNotContain("enum Status ");
        // Well-known types are never prefixed
        assertThat(sdl).doesNotContain("ShopDateTime").doesNotContain("ShopTimestamp");
        assertThat(builder.getFederationKeys()).containsKey("ShopItem").doesNotContainKey("Item");
        assertThat(builder.getRelationships()).singleElement().satisfies(r -> {
            assertThat(r.parentType()).isEqualTo("ShopItem");
            assertThat(r.loaderName()).isEqualTo("ShopOwner");
        });
    }

    @Test
    @DisplayName(
            "GIVEN a prefixed service and an explicit (shiguchi.type).name WHEN building SHOULD keep the explicit name unprefixed")
    void GIVEN_prefixAndExplicitName_WHEN_building_SHOULD_keepExplicitNameUnprefixed() {
        GatewayProperties properties = new GatewayProperties();
        ServiceDefinition alpha = SdlFixture.service("alpha");
        alpha.setGraphqlTypePrefix("Alpha");
        GrpcRouteRegistry registry = new GrpcRouteRegistry();
        SdlFixture.register(
                registry, alpha, inventory("alpha.v1", "Product", null), List.of(Route.query("GetItem", "item")));

        String sdl = SdlFixture.builder(registry, properties).getGeneratedSdl();

        assertThat(sdl)
                .contains("type Product {")
                .doesNotContain("AlphaProduct")
                .contains("enum AlphaKind {");
    }

    @Test
    @DisplayName(
            "GIVEN two services with different prefixes reaching one shared type WHEN building SHOULD use the first service's prefix and warn")
    void GIVEN_sharedTypeAndDifferentPrefixes_WHEN_building_SHOULD_useFirstServicePrefixAndWarn() {
        GatewayProperties properties = new GatewayProperties();
        ServiceDefinition zeta = SdlFixture.service("zeta");
        zeta.setGraphqlTypePrefix("Z");
        ServiceDefinition alpha = SdlFixture.service("alpha");
        alpha.setGraphqlTypePrefix("A");
        // Declaration order, not the name, decides: zeta is declared first
        properties.getServices().add(zeta);
        properties.getServices().add(alpha);
        FileDescriptor stamps = stamps();
        GrpcRouteRegistry registry = new GrpcRouteRegistry();
        SdlFixture.register(registry, alpha, stamps, List.of(Route.query("GetStamp", "stampA")));
        SdlFixture.register(registry, zeta, stamps, List.of(Route.query("GetStamp", "stampZ")));

        String sdl = SdlFixture.builder(registry, properties).getGeneratedSdl();

        assertThat(sdl).contains("type ZStamp {").doesNotContain("type AStamp {");
        assertThat(warnings("prefix conflict: stamps.v1.Stamp "))
                .singleElement()
                .satisfies(w -> assertThat(w)
                        .contains("stamps.v1.Stamp")
                        .contains("ZStamp")
                        .contains("AStamp"));
    }

    @Test
    @DisplayName("GIVEN a prefix that cannot start a GraphQL name WHEN building SHOULD fail naming the service")
    void GIVEN_illegalPrefix_WHEN_building_SHOULD_failNamingService() {
        ServiceDefinition alpha = SdlFixture.service("alpha");
        alpha.setGraphqlTypePrefix("9x");
        GrpcRouteRegistry registry = new GrpcRouteRegistry();
        SdlFixture.register(
                registry, alpha, inventory("alpha.v1", null, null), List.of(Route.query("GetItem", "item")));

        assertThatThrownBy(() -> SdlFixture.builder(registry, new GatewayProperties()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("alpha")
                .hasMessageContaining("9x");
    }

    // ------------------------------------------------------------------ name resolution

    @Test
    @DisplayName(
            "GIVEN a prefixed service WHEN resolving configured names SHOULD accept the GraphQL name, the full name and a unique simple name")
    void GIVEN_prefixedService_WHEN_resolvingConfiguredNames_SHOULD_acceptEverySpelling() {
        ServiceDefinition shop = SdlFixture.service("shop");
        shop.setGraphqlTypePrefix("Shop");
        GrpcRouteRegistry registry = new GrpcRouteRegistry();
        SdlFixture.register(registry, shop, GraphQlSchemaGoldenSdlTest.SHOP, List.of(Route.query("GetItem", "item")));

        GraphQlSchemaBuilder builder = SdlFixture.builder(registry, new GatewayProperties());
        GraphQlTypeNames names = builder.typeNames();

        assertThat(names.canonical("ShopItem")).isEqualTo("ShopItem");
        assertThat(names.canonical("shop.v1.Item")).isEqualTo("ShopItem");
        assertThat(names.canonical(".shop.v1.Item")).isEqualTo("ShopItem");
        assertThat(names.canonical("Item")).isEqualTo("ShopItem");
        assertThat(names.canonical("Unknown")).isEqualTo("Unknown");
    }

    @Test
    @DisplayName("GIVEN two types sharing a simple name WHEN resolving that simple name SHOULD leave it as written")
    void GIVEN_ambiguousSimpleName_WHEN_resolving_SHOULD_leaveItAsWritten() {
        GatewayProperties properties = new GatewayProperties();
        GrpcRouteRegistry registry = twoInventories(properties, "BetaItem", "BetaKind");

        GraphQlTypeNames names = SdlFixture.builder(registry, properties).typeNames();

        assertThat(names.canonical("beta.v1.Item")).isEqualTo("BetaItem");
        assertThat(names.canonical("alpha.v1.Item")).isEqualTo("Item");
        assertThat(names.canonical("Item")).isEqualTo("Item");
    }

    @Test
    @DisplayName(
            "GIVEN two packages that each define Item WHEN resolves_type names each by its full name SHOULD point each companion at its own type")
    void GIVEN_sameMessageNameInTwoPackages_WHEN_resolvesTypeUsesFullNames_SHOULD_resolveEachToItsOwnType() {
        GatewayProperties properties = new GatewayProperties();
        GrpcRouteRegistry registry = twoInventories(properties, "BetaItem", "BetaKind");
        FileDescriptorProto orders = FileDescriptorProto.newBuilder()
                .setName("orders/v1/orders.proto")
                .setSyntax("proto3")
                .setPackage("orders.v1")
                .addDependency("shiguchi/graphql.proto")
                .addMessageType(messageType(
                        "Order",
                        string("id", 1),
                        SdlFixture.withRule(
                                string("alpha_owner_id", 2),
                                FieldRule.newBuilder()
                                        .addResolvesType("alpha.v1.Item")
                                        .build()),
                        SdlFixture.withRule(
                                string("beta_owner_id", 3),
                                FieldRule.newBuilder()
                                        .addResolvesType(".beta.v1.Item")
                                        .build())))
                .addMessageType(messageType("GetOrderRequest", string("id", 1)))
                .addService(serviceProto(
                        "OrderService", method("GetOrder", ".orders.v1.GetOrderRequest", ".orders.v1.Order")))
                .build();
        SdlFixture.register(
                registry,
                SdlFixture.service("orders"),
                SdlFixture.build(orders, GraphQlProto.getDescriptor()),
                List.of(Route.query("GetOrder", "order")));

        String sdl = SdlFixture.builder(registry, properties).getGeneratedSdl();

        assertThat(sdl).contains("  alphaOwner: Item\n").contains("  betaOwner: BetaItem\n");
    }

    // ------------------------------------------------------------------ fixtures

    /**
     * Services {@code alpha} and {@code beta}, each exposing {@code <pkg>.Item} (with an enum
     * {@code <pkg>.Kind}); beta's item and kind optionally renamed.
     */
    private static GrpcRouteRegistry twoInventories(GatewayProperties properties, String betaItem, String betaKind) {
        ServiceDefinition alpha = SdlFixture.service("alpha");
        ServiceDefinition beta = SdlFixture.service("beta");
        properties.getServices().add(alpha);
        properties.getServices().add(beta);
        GrpcRouteRegistry registry = new GrpcRouteRegistry();
        SdlFixture.register(
                registry, alpha, inventory("alpha.v1", null, null), List.of(Route.query("GetItem", "alphaItem")));
        SdlFixture.register(
                registry, beta, inventory("beta.v1", betaItem, betaKind), List.of(Route.query("GetItem", "betaItem")));
        return registry;
    }

    /** {@code <pkg>.Item {id, owner_id, kind: <pkg>.Kind}} served by {@code ItemService}. */
    static FileDescriptor inventory(String pkg, String itemName, String kindName) {
        DescriptorProto.Builder item =
                messageType("Item", string("id", 1), string("owner_id", 2), enumField("kind", 3, "." + pkg + ".Kind"));
        if (itemName != null) {
            item.setOptions(MessageOptions.newBuilder()
                    .setExtension(
                            GraphQlProto.type,
                            TypeRule.newBuilder().setName(itemName).build()));
        }
        EnumDescriptorProto.Builder kind = enumType("Kind", "KIND_UNSPECIFIED", "BIG");
        if (kindName != null) {
            kind.setOptions(EnumOptions.newBuilder()
                    .setExtension(
                            GraphQlProto.enumType,
                            EnumTypeRule.newBuilder().setName(kindName).build()));
        }
        FileDescriptorProto proto = FileDescriptorProto.newBuilder()
                .setName(pkg.replace('.', '/') + "/inventory.proto")
                .setSyntax("proto3")
                .setPackage(pkg)
                .addDependency("shiguchi/graphql.proto")
                .addEnumType(kind)
                .addMessageType(item)
                .addMessageType(messageType("GetItemRequest", string("id", 1)))
                .addService(serviceProto(
                        "ItemService",
                        method("GetItem", "." + pkg + ".GetItemRequest", "." + pkg + ".Item"),
                        method("GetOther", "." + pkg + ".GetItemRequest", "." + pkg + ".Item"),
                        method("SaveItem", "." + pkg + ".Item", "." + pkg + ".Item")))
                .build();
        return SdlFixture.build(proto, GraphQlProto.getDescriptor());
    }

    /** {@code stamps.v1.Stamp {at: Timestamp, until: Timestamp}}: a well-known type used twice. */
    private static FileDescriptor stamps() {
        FileDescriptorProto proto = FileDescriptorProto.newBuilder()
                .setName("stamps/v1/stamps.proto")
                .setSyntax("proto3")
                .setPackage("stamps.v1")
                .addDependency("google/protobuf/timestamp.proto")
                .addMessageType(messageType(
                        "Stamp",
                        message("at", 1, ".google.protobuf.Timestamp"),
                        message("until", 2, ".google.protobuf.Timestamp")))
                .addMessageType(messageType("GetStampRequest", string("id", 1)))
                .addService(serviceProto(
                        "StampService", method("GetStamp", ".stamps.v1.GetStampRequest", ".stamps.v1.Stamp")))
                .build();
        return SdlFixture.build(proto, TimestampProto.getDescriptor());
    }

    /** Service {@code gamma} exposing a message {@code gamma.v1.Kind}, clashing with the enum {@code alpha.v1.Kind}. */
    private static void registerGammaKind(GrpcRouteRegistry registry) {
        FileDescriptor kinds = SdlFixture.build(FileDescriptorProto.newBuilder()
                .setName("gamma/v1/kinds.proto")
                .setSyntax("proto3")
                .setPackage("gamma.v1")
                .addMessageType(messageType("Kind", string("label", 1)))
                .addMessageType(messageType("GetKindRequest", string("id", 1)))
                .addService(
                        serviceProto("KindService", method("GetKind", ".gamma.v1.GetKindRequest", ".gamma.v1.Kind")))
                .build());
        SdlFixture.register(registry, SdlFixture.service("gamma"), kinds, List.of(Route.query("GetKind", "kind")));
    }

    private List<String> warnings(String containing) {
        return logs.list.stream()
                .filter(e -> e.getLevel() == Level.WARN)
                .map(ILoggingEvent::getFormattedMessage)
                .filter(m -> m.contains(containing))
                .toList();
    }

    private static int count(String haystack, String needle) {
        int n = 0;
        for (int i = haystack.indexOf(needle); i >= 0; i = haystack.indexOf(needle, i + 1)) n++;
        return n;
    }
}
