package dev.appiaworks.shiguchi.graphql.starter;

import static org.assertj.core.api.Assertions.assertThat;

import com.google.protobuf.DescriptorProtos;
import com.google.protobuf.DescriptorProtos.DescriptorProto;
import com.google.protobuf.DescriptorProtos.EnumDescriptorProto;
import com.google.protobuf.DescriptorProtos.EnumOptions;
import com.google.protobuf.DescriptorProtos.EnumValueDescriptorProto;
import com.google.protobuf.DescriptorProtos.FieldDescriptorProto;
import com.google.protobuf.DescriptorProtos.FieldOptions;
import com.google.protobuf.DescriptorProtos.FileDescriptorProto;
import com.google.protobuf.DescriptorProtos.FileDescriptorSet;
import com.google.protobuf.DescriptorProtos.MessageOptions;
import com.google.protobuf.DescriptorProtos.MethodDescriptorProto;
import com.google.protobuf.DescriptorProtos.MethodOptions;
import com.google.protobuf.DescriptorProtos.ServiceDescriptorProto;
import com.google.protobuf.Descriptors.Descriptor;
import com.google.protobuf.Descriptors.FileDescriptor;
import com.google.protobuf.DynamicMessage;
import com.google.protobuf.Struct;
import com.google.protobuf.Value;
import com.google.protobuf.util.JsonFormat;
import dev.appiaworks.shiguchi.proto.EnumTypeRule;
import dev.appiaworks.shiguchi.proto.FieldRule;
import dev.appiaworks.shiguchi.proto.GraphQlProto;
import dev.appiaworks.shiguchi.proto.GraphQlRule;
import dev.appiaworks.shiguchi.proto.GraphQlRule.Op;
import dev.appiaworks.shiguchi.proto.TypeRule;
import dev.appiaworks.shiguchi.serde.DynamicMessageMarshaller;
import io.grpc.MethodDescriptor.MethodType;
import io.grpc.Server;
import io.grpc.ServerBuilder;
import io.grpc.ServerServiceDefinition;
import io.grpc.stub.ServerCalls;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.SpringBootConfiguration;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.core.env.Environment;
import org.springframework.http.MediaType;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.web.reactive.function.client.WebClient;

/**
 * Two proto packages that both define {@code Customer} and {@code Tier}, served by one in-process
 * gRPC backend: billing's pair is renamed with {@code (shiguchi.type).name} and
 * {@code (shiguchi.enum_type).name}, so the schema carries four distinct types (and
 * {@code fail-on-type-collision} lets the context start). The renamed type keeps working as a
 * query result, a relationship parent (whose target is given by proto full name), a DataLoader
 * entity ({@code loader_for} by full name and by GraphQL name) and a federation entity.
 */
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
            "shiguchi.ui.enabled=false",
            "shiguchi.openapi.enabled=false",
            "shiguchi.graphql.federation.enabled=true",
            "shiguchi.graphql.fail-on-type-collision=true"
        })
@DisplayName("GraphQL type renames end to end (Boot 4)")
class GraphQlTypeRenameEndToEndTest {

    @SpringBootConfiguration
    @EnableAutoConfiguration
    static class TestApp {}

    private static final FieldOptions ID_KEY = FieldOptions.newBuilder()
            .setExtension(
                    GraphQlProto.field,
                    FieldRule.newBuilder().setId(true).setBatchKey(true).build())
            .build();

    private static final FileDescriptor CRM = buildCrm();
    private static final FileDescriptor BILLING = buildBilling();
    private static final List<String> CALLS = new CopyOnWriteArrayList<>();

    private static final Server BACKEND = startBackend();
    private static final Path PB_FILE = writeDescriptorSet();

    @DynamicPropertySource
    static void backend(DynamicPropertyRegistry registry) {
        registry.add("shiguchi.services[0].name", () -> "accounts");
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
    void bindClient() {
        client = WebClient.create("http://localhost:" + environment.getRequiredProperty("local.server.port"));
        CALLS.clear();
    }

    private Struct graphql(String query, Map<String, Object> variables) throws Exception {
        String body = client.post()
                .uri("/graphql")
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue(Map.of("query", query, "variables", variables))
                .retrieve()
                .bodyToMono(String.class)
                .block(Duration.ofSeconds(30));
        Struct.Builder b = Struct.newBuilder();
        JsonFormat.parser().merge(body, b);
        return b.build();
    }

    private static Struct data(Struct response) {
        assertThat(response.containsFields("errors")).as(response.toString()).isFalse();
        return response.getFieldsOrThrow("data").getStructValue();
    }

    @Test
    @DisplayName(
            "GIVEN two packages defining Customer and Tier, one pair renamed WHEN reading the schema SHOULD expose four distinct types")
    void GIVEN_sameNamedTypesOneRenamed_WHEN_readingSchema_SHOULD_exposeFourDistinctTypes() throws Exception {
        String sdl = data(graphql("{ _service { sdl } }", Map.of()))
                .getFieldsOrThrow("_service")
                .getStructValue()
                .getFieldsOrThrow("sdl")
                .getStringValue();

        assertThat(sdl)
                .contains("type Customer ")
                .contains("type BillingCustomer ")
                .contains("enum Tier ")
                .contains("enum BillingTier ");
    }

    @Test
    @DisplayName(
            "GIVEN a renamed message and enum WHEN querying both packages SHOULD answer each under its own type with its own enum values")
    void GIVEN_renamedMessageAndEnum_WHEN_queryingBothPackages_SHOULD_answerEachUnderItsOwnType() throws Exception {
        Struct data = data(graphql(
                "{ customers(ids: [\"1\"]) { items { __typename id name tier } }"
                        + " billingCustomers(ids: [\"9\"]) { items { __typename id balance tier } } }",
                Map.of()));

        Struct crm = data.getFieldsOrThrow("customers")
                .getStructValue()
                .getFieldsOrThrow("items")
                .getListValue()
                .getValues(0)
                .getStructValue();
        assertThat(crm.getFieldsOrThrow("__typename").getStringValue()).isEqualTo("Customer");
        assertThat(crm.getFieldsOrThrow("tier").getStringValue()).isEqualTo("PLATINUM");

        Struct billing = data.getFieldsOrThrow("billingCustomers")
                .getStructValue()
                .getFieldsOrThrow("items")
                .getListValue()
                .getValues(0)
                .getStructValue();
        assertThat(billing.getFieldsOrThrow("__typename").getStringValue()).isEqualTo("BillingCustomer");
        assertThat(billing.getFieldsOrThrow("balance").getNumberValue()).isEqualTo(90.0);
        assertThat(billing.getFieldsOrThrow("tier").getStringValue()).isEqualTo("OVERDUE");
    }

    @Test
    @DisplayName(
            "GIVEN a relationship on the renamed type targeting the other Customer by full name WHEN querying it SHOULD resolve through the DataLoader")
    void GIVEN_relationshipOnRenamedType_WHEN_querying_SHOULD_resolveThroughDataLoader() throws Exception {
        Struct data = data(graphql(
                "{ billingCustomers(ids: [\"9\", \"8\"]) { items { id crm { __typename id name } } } }", Map.of()));

        List<Value> items = data.getFieldsOrThrow("billingCustomers")
                .getStructValue()
                .getFieldsOrThrow("items")
                .getListValue()
                .getValuesList();
        assertThat(items)
                .extracting(i -> i.getStructValue()
                        .getFieldsOrThrow("crm")
                        .getStructValue()
                        .getFieldsOrThrow("name")
                        .getStringValue())
                .containsExactly("Crm 109", "Crm 108");
        assertThat(items)
                .extracting(i -> i.getStructValue()
                        .getFieldsOrThrow("crm")
                        .getStructValue()
                        .getFieldsOrThrow("__typename")
                        .getStringValue())
                .containsOnly("Customer");
        // One batched call to the crm loader for both parents
        assertThat(CALLS).containsExactly("billing:[9, 8]", "crm:[109, 108]");
    }

    @Test
    @DisplayName(
            "GIVEN federation enabled WHEN _entities gets representations of the renamed and the plain Customer SHOULD resolve each through its own loader")
    void GIVEN_federation_WHEN_entitiesOfRenamedAndPlainType_SHOULD_resolveEachThroughItsLoader() throws Exception {
        Struct data = data(graphql(
                "query($reps: [_Any!]!) { _entities(representations: $reps) { __typename"
                        + " ... on BillingCustomer { id balance } ... on Customer { id name } } }",
                Map.of(
                        "reps",
                        List.of(
                                Map.of("__typename", "BillingCustomer", "id", "5"),
                                Map.of("__typename", "Customer", "id", "6")))));

        List<Value> entities = data.getFieldsOrThrow("_entities").getListValue().getValuesList();
        assertThat(entities).hasSize(2);
        Struct billing = entities.get(0).getStructValue();
        assertThat(billing.getFieldsOrThrow("__typename").getStringValue()).isEqualTo("BillingCustomer");
        assertThat(billing.getFieldsOrThrow("balance").getNumberValue()).isEqualTo(50.0);
        Struct crm = entities.get(1).getStructValue();
        assertThat(crm.getFieldsOrThrow("__typename").getStringValue()).isEqualTo("Customer");
        assertThat(crm.getFieldsOrThrow("name").getStringValue()).isEqualTo("Crm 6");
    }

    // ------------------------------------------------------------------ descriptors

    /** crm.v1.Customer {id, name, tier: crm.v1.Tier}; Crm/GetCustomers is its loader, by full name. */
    private static FileDescriptor buildCrm() {
        return file(
                "crm.v1",
                enumType("Tier", null, "TIER_UNSPECIFIED", "GOLD", "PLATINUM"),
                DescriptorProto.newBuilder()
                        .setName("Customer")
                        .addField(field("id", 1, FieldDescriptorProto.Type.TYPE_STRING, null)
                                .setOptions(ID_KEY))
                        .addField(field("name", 2, FieldDescriptorProto.Type.TYPE_STRING, null))
                        .addField(field("tier", 3, FieldDescriptorProto.Type.TYPE_ENUM, ".crm.v1.Tier")),
                "Crm",
                "customers",
                "crm.v1.Customer");
    }

    /**
     * billing.v1.Customer, renamed BillingCustomer {id, balance, tier: BillingTier, crm_id resolving
     * crm.v1.Customer}; Billing/GetCustomers is its loader, by GraphQL name.
     */
    private static FileDescriptor buildBilling() {
        return file(
                "billing.v1",
                enumType("Tier", "BillingTier", "TIER_UNSPECIFIED", "CURRENT", "OVERDUE"),
                DescriptorProto.newBuilder()
                        .setName("Customer")
                        .setOptions(MessageOptions.newBuilder()
                                .setExtension(
                                        GraphQlProto.type,
                                        TypeRule.newBuilder()
                                                .setName("BillingCustomer")
                                                .build()))
                        .addField(field("id", 1, FieldDescriptorProto.Type.TYPE_STRING, null)
                                .setOptions(ID_KEY))
                        .addField(field("balance", 2, FieldDescriptorProto.Type.TYPE_DOUBLE, null))
                        .addField(field("tier", 3, FieldDescriptorProto.Type.TYPE_ENUM, ".billing.v1.Tier"))
                        .addField(field("crm_id", 4, FieldDescriptorProto.Type.TYPE_STRING, null)
                                .setOptions(FieldOptions.newBuilder()
                                        .setExtension(
                                                GraphQlProto.field,
                                                FieldRule.newBuilder()
                                                        .addResolvesType("crm.v1.Customer")
                                                        .build()))),
                "Billing",
                "billingCustomers",
                "BillingCustomer");
    }

    private static FileDescriptor file(
            String pkg,
            EnumDescriptorProto.Builder tier,
            DescriptorProto.Builder customer,
            String service,
            String queryName,
            String loaderFor) {
        try {
            FileDescriptorProto proto = FileDescriptorProto.newBuilder()
                    .setName(pkg.replace('.', '/') + "/customers.proto")
                    .setSyntax("proto3")
                    .setPackage(pkg)
                    .addDependency("shiguchi/graphql.proto")
                    .addEnumType(tier)
                    .addMessageType(customer)
                    .addMessageType(DescriptorProto.newBuilder()
                            .setName(service + "GetCustomersRequest")
                            .addField(field("ids", 1, FieldDescriptorProto.Type.TYPE_STRING, null)
                                    .setLabel(FieldDescriptorProto.Label.LABEL_REPEATED)))
                    .addMessageType(DescriptorProto.newBuilder()
                            .setName(service + "Customers")
                            .addField(field("items", 1, FieldDescriptorProto.Type.TYPE_MESSAGE, "." + pkg + ".Customer")
                                    .setLabel(FieldDescriptorProto.Label.LABEL_REPEATED)))
                    .addService(ServiceDescriptorProto.newBuilder()
                            .setName(service)
                            .addMethod(MethodDescriptorProto.newBuilder()
                                    .setName("GetCustomers")
                                    .setInputType("." + pkg + "." + service + "GetCustomersRequest")
                                    .setOutputType("." + pkg + "." + service + "Customers")
                                    .setOptions(MethodOptions.newBuilder()
                                            .setExtension(
                                                    GraphQlProto.graphql,
                                                    GraphQlRule.newBuilder()
                                                            .setName(queryName)
                                                            .setType(Op.QUERY)
                                                            .setLoaderFor(loaderFor)
                                                            .setLoaderIdsField("ids")
                                                            .setLoaderResultField("items")
                                                            .build()))))
                    .build();
            return FileDescriptor.buildFrom(proto, new FileDescriptor[] {GraphQlProto.getDescriptor()});
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static EnumDescriptorProto.Builder enumType(String name, String rename, String... values) {
        EnumDescriptorProto.Builder e = EnumDescriptorProto.newBuilder().setName(name);
        for (int i = 0; i < values.length; i++) {
            e.addValue(EnumValueDescriptorProto.newBuilder().setName(values[i]).setNumber(i));
        }
        if (rename != null) {
            e.setOptions(EnumOptions.newBuilder()
                    .setExtension(
                            GraphQlProto.enumType,
                            EnumTypeRule.newBuilder().setName(rename).build()));
        }
        return e;
    }

    private static FieldDescriptorProto.Builder field(
            String name, int number, FieldDescriptorProto.Type type, String typeName) {
        FieldDescriptorProto.Builder b = FieldDescriptorProto.newBuilder()
                .setName(name)
                .setNumber(number)
                .setType(type)
                .setLabel(FieldDescriptorProto.Label.LABEL_OPTIONAL);
        if (typeName != null) b.setTypeName(typeName);
        return b;
    }

    private static Path writeDescriptorSet() {
        try {
            Path path = Files.createTempFile("type-rename", ".pb");
            FileDescriptorSet set = FileDescriptorSet.newBuilder()
                    .addFile(DescriptorProtos.getDescriptor().toProto())
                    .addFile(GraphQlProto.getDescriptor().toProto())
                    .addFile(CRM.toProto())
                    .addFile(BILLING.toProto())
                    .build();
            Files.write(path, set.toByteArray());
            return path;
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    // ------------------------------------------------------------------ backend

    private static DynamicMessage crmCustomer(Descriptor type, String id) {
        return DynamicMessage.newBuilder(type)
                .setField(type.findFieldByName("id"), id)
                .setField(type.findFieldByName("name"), "Crm " + id)
                .setField(
                        type.findFieldByName("tier"),
                        type.findFieldByName("tier").getEnumType().findValueByName("PLATINUM"))
                .build();
    }

    private static DynamicMessage billingCustomer(Descriptor type, String id) {
        return DynamicMessage.newBuilder(type)
                .setField(type.findFieldByName("id"), id)
                .setField(type.findFieldByName("balance"), Double.parseDouble(id) * 10)
                .setField(
                        type.findFieldByName("tier"),
                        type.findFieldByName("tier").getEnumType().findValueByName("OVERDUE"))
                .setField(type.findFieldByName("crm_id"), "10" + id)
                .build();
    }

    private interface Entity {
        DynamicMessage of(Descriptor type, String id);
    }

    private static ServerServiceDefinition service(FileDescriptor file, String label, Entity entity) {
        String serviceName = file.getServices().get(0).getFullName();
        Descriptor request =
                file.findMessageTypeByName(file.getServices().get(0).getName() + "GetCustomersRequest");
        Descriptor response =
                file.findMessageTypeByName(file.getServices().get(0).getName() + "Customers");
        Descriptor customer = file.findMessageTypeByName("Customer");
        var method = io.grpc.MethodDescriptor.<DynamicMessage, DynamicMessage>newBuilder()
                .setType(MethodType.UNARY)
                .setFullMethodName(serviceName + "/GetCustomers")
                .setRequestMarshaller(DynamicMessageMarshaller.forDescriptor(request))
                .setResponseMarshaller(DynamicMessageMarshaller.forDescriptor(response))
                .build();
        return ServerServiceDefinition.builder(serviceName)
                .addMethod(method, ServerCalls.asyncUnaryCall((req, observer) -> {
                    @SuppressWarnings("unchecked")
                    List<String> ids = (List<String>) req.getField(request.findFieldByName("ids"));
                    CALLS.add(label + ":" + ids);
                    DynamicMessage.Builder reply = DynamicMessage.newBuilder(response);
                    for (String id : ids) {
                        reply.addRepeatedField(response.findFieldByName("items"), entity.of(customer, id));
                    }
                    observer.onNext(reply.build());
                    observer.onCompleted();
                }))
                .build();
    }

    private static Server startBackend() {
        try {
            return ServerBuilder.forPort(0)
                    .addService(service(CRM, "crm", GraphQlTypeRenameEndToEndTest::crmCustomer))
                    .addService(service(BILLING, "billing", GraphQlTypeRenameEndToEndTest::billingCustomer))
                    .build()
                    .start();
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }
}
