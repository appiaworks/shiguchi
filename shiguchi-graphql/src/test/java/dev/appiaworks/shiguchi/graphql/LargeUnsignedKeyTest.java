package dev.appiaworks.shiguchi.graphql;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.google.protobuf.DescriptorProtos;
import com.google.protobuf.DescriptorProtos.DescriptorProto;
import com.google.protobuf.DescriptorProtos.FieldDescriptorProto;
import com.google.protobuf.DescriptorProtos.FieldOptions;
import com.google.protobuf.DescriptorProtos.FileDescriptorProto;
import com.google.protobuf.DescriptorProtos.FileDescriptorSet;
import com.google.protobuf.DescriptorProtos.MethodDescriptorProto;
import com.google.protobuf.DescriptorProtos.MethodOptions;
import com.google.protobuf.DescriptorProtos.ServiceDescriptorProto;
import com.google.protobuf.Descriptors.Descriptor;
import com.google.protobuf.Descriptors.FieldDescriptor;
import com.google.protobuf.Descriptors.FileDescriptor;
import com.google.protobuf.DynamicMessage;
import dev.appiaworks.protobuf.extras.serde.ProtoMapConverter;
import dev.appiaworks.protobuf.extras.serde.WireJsonTranscoder;
import dev.appiaworks.shiguchi.config.GatewayMode;
import dev.appiaworks.shiguchi.config.GatewayProperties;
import dev.appiaworks.shiguchi.config.ServiceDefinition;
import dev.appiaworks.shiguchi.grpc.GrpcDescriptorCache;
import dev.appiaworks.shiguchi.proto.FieldRule;
import dev.appiaworks.shiguchi.proto.GraphQlProto;
import dev.appiaworks.shiguchi.proto.GraphQlRule;
import dev.appiaworks.shiguchi.proto.GraphQlRule.Op;
import dev.appiaworks.shiguchi.proto.ResolvesMany;
import dev.appiaworks.shiguchi.rest.GrpcRequestBuilder;
import dev.appiaworks.shiguchi.rest.MergeSpecResolver;
import dev.appiaworks.shiguchi.rest.ReactiveGrpcDispatcher;
import dev.appiaworks.shiguchi.routing.DynamicRouteLoader;
import dev.appiaworks.shiguchi.routing.GrpcChannelFactory;
import dev.appiaworks.shiguchi.routing.GrpcRouteRegistry;
import dev.appiaworks.shiguchi.serde.DynamicMessageMarshaller;
import dev.appiaworks.shiguchi.serde.DynamicProtoSerde;
import dev.appiaworks.shiguchi.serde.SerdeSelector;
import dev.appiaworks.shiguchi.serde.StaticSerdeDetector;
import graphql.ExecutionInput;
import graphql.ExecutionResult;
import graphql.GraphQL;
import graphql.schema.DataFetcher;
import graphql.schema.FieldCoordinates;
import graphql.schema.GraphQLCodeRegistry;
import graphql.schema.idl.RuntimeWiring;
import graphql.schema.idl.SchemaGenerator;
import graphql.schema.idl.SchemaParser;
import graphql.schema.idl.TypeDefinitionRegistry;
import io.grpc.ManagedChannel;
import io.grpc.ManagedChannelBuilder;
import io.grpc.Metadata;
import io.grpc.Server;
import io.grpc.ServerBuilder;
import io.grpc.ServerServiceDefinition;
import io.grpc.stub.ServerCalls;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.stream.Stream;
import org.dataloader.DataLoaderFactory;
import org.dataloader.DataLoaderRegistry;
import org.dataloader.MappedBatchLoader;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;

/** Keys read from a response and sent back to a backend keep their unsigned value. */
@DisplayName("Large unsigned keys in nested loads")
class LargeUnsignedKeyTest {

    private static final FileDescriptor FILE = buildFile();
    private static final List<Object> RECEIVED = new CopyOnWriteArrayList<>();

    private static Server backend;
    private static Path pbFile;
    private static ManagedChannel channel;
    private static BatchLoaderPipeline pipeline;
    private static GraphQL graphQl;
    private static GraphQlEnricher enricher;

    @BeforeAll
    static void start() throws Exception {
        backend = ServerBuilder.forPort(0).addService(service()).build().start();
        pbFile = Files.createTempFile("unsigned", ".pb");
        Files.write(
                pbFile,
                FileDescriptorSet.newBuilder()
                        .addFile(DescriptorProtos.getDescriptor().toProto())
                        .addFile(GraphQlProto.getDescriptor().toProto())
                        .addFile(FILE.toProto())
                        .build()
                        .toByteArray());

        GatewayProperties props = new GatewayProperties();
        ServiceDefinition definition = new ServiceDefinition();
        definition.setName("unsigned");
        definition.setMode(GatewayMode.PB_FILE);
        definition.setPbDescriptorPath(pbFile.toString());
        definition.setHost("localhost");
        definition.setPort(backend.getPort());
        props.setServices(new ArrayList<>(List.of(definition)));

        GrpcRouteRegistry registry = new GrpcRouteRegistry();
        channel = ManagedChannelBuilder.forAddress("localhost", backend.getPort())
                .usePlaintext()
                .build();
        GrpcChannelFactory channels = mock(GrpcChannelFactory.class);
        when(channels.build(any())).thenReturn(channel);
        GrpcDescriptorCache descriptors = new GrpcDescriptorCache();
        DynamicProtoSerde serde = new DynamicProtoSerde(descriptors);
        new DynamicRouteLoader(
                        props,
                        registry,
                        Optional.empty(),
                        serde,
                        new StaticSerdeDetector(),
                        new dev.appiaworks.shiguchi.serde.DynamicSerializerFactory(),
                        channels,
                        new MergeSpecResolver(props, List.of(), registry))
                .load();
        ReactiveGrpcDispatcher dispatcher = new ReactiveGrpcDispatcher(
                new GrpcRequestBuilder(),
                new SerdeSelector(new StaticSerdeDetector(), serde),
                descriptors,
                new WireJsonTranscoder(),
                props);
        GrpcBatchDataLoaderRegistrar loaders = new GrpcBatchDataLoaderRegistrar(registry, dispatcher, props);
        loaders.scan();
        var config = props.getGraphql().getDataLoader();
        pipeline = new BatchLoaderPipeline(loaders, null, config, List.of(), new DataLoaderCaches(config));

        GraphQlContributor roots = new GraphQlContributor() {
            @Override
            public void contributeSchema(Schema schema) {
                schema.type(
                        "Roots",
                        "extend type Query { owner: " + schema.objectType(type("Owner")) + " bigOwner: "
                                + schema.objectType(type("BigOwner")) + " }");
            }

            @Override
            public void contributeDataFetchers(GraphQLCodeRegistry.Builder code) {
                for (String field : List.of("owner", "bigOwner")) {
                    code.dataFetcher(FieldCoordinates.coordinates("Query", field), (DataFetcher<Object>)
                            env -> env.getGraphQlContext().get("source"));
                }
            }
        };
        GraphQlSchemaBuilder schemaBuilder = new GraphQlSchemaBuilder(
                registry, new RelayConnectionTransformer(), new GraphQlPaginationArgInjector(), props);
        schemaBuilder.setContributors(List.of(roots));
        schemaBuilder.build();
        TypeDefinitionRegistry types = new SchemaParser().parse(schemaBuilder.getGeneratedSdl());
        GraphQLCodeRegistry.Builder code = GraphQLCodeRegistry.newCodeRegistry();
        new GatewayDataFetcherRegistrar(registry, mock(DynamicGraphQlDataFetcher.class), props, schemaBuilder)
                .register(code, types);
        roots.contributeDataFetchers(code);
        RuntimeWiring.Builder wiring = RuntimeWiring.newRuntimeWiring().codeRegistry(code);
        new dev.appiaworks.shiguchi.graphql.scalars.GatewayJsonScalar().addScalar(wiring);
        new dev.appiaworks.shiguchi.graphql.scalars.GatewayGoogleTypeScalars().addScalars(wiring);
        new dev.appiaworks.shiguchi.graphql.scalars.GatewayDateTimeScalar().addScalar(wiring);
        wiring.scalar(graphql.schema.GraphQLScalarType.newScalar()
                .name("Void")
                .coercing(new dev.appiaworks.shiguchi.graphql.scalars.VoidScalar())
                .build());
        graphQl = GraphQL.newGraphQL(new SchemaGenerator().makeExecutableSchema(types, wiring.build()))
                .build();
        enricher = new GraphQlEnricher(pipeline, schemaBuilder, registry);
    }

    @AfterAll
    static void stop() throws Exception {
        channel.shutdownNow();
        backend.shutdownNow();
        Files.deleteIfExists(pbFile);
    }

    @BeforeEach
    void reset() {
        RECEIVED.clear();
    }

    static Stream<Arguments> uint32Keys() {
        return Stream.of(Arguments.of("2147483647"), Arguments.of("2147483648"), Arguments.of("4294967295"));
    }

    static Stream<Arguments> uint64Keys() {
        return Stream.of(
                Arguments.of("9223372036854775807"),
                Arguments.of("9223372036854775808"),
                Arguments.of("18446744073709551615"));
    }

    @ParameterizedTest
    @MethodSource("uint32Keys")
    @DisplayName("GIVEN a uint32 key in a response WHEN nested loads follow it SHOULD send and match its value")
    void given_uint32Key_when_loaded_should_roundTrip(String key) {
        int signed = Integer.parseUnsignedInt(key);
        Map<String, Object> source = source("Owner", Map.of("id", signed, "item_id", signed), "item_ids", signed);

        Map<String, Object> owner =
                query("{ owner { item { name } items { name } childs { name } } }", "owner", source);

        assertThat(owner.get("item")).isEqualTo(Map.of("name", "n" + key));
        assertThat(owner.get("items")).isEqualTo(List.of(Map.of("name", "n" + key)));
        assertThat(owner.get("childs")).isEqualTo(List.of(Map.of("name", "c" + key)));
        assertThat(RECEIVED).containsOnly(key);
    }

    @ParameterizedTest
    @MethodSource("uint64Keys")
    @DisplayName("GIVEN a uint64 key in a response WHEN nested loads follow it SHOULD send and match its value")
    void given_uint64Key_when_loaded_should_roundTrip(String key) {
        long signed = Long.parseUnsignedLong(key);
        Map<String, Object> source = source("BigOwner", Map.of("id", signed, "big_id", signed), "big_ids", signed);

        Map<String, Object> owner =
                query("{ bigOwner { big { name } bigs { name } bigChilds { name } } }", "bigOwner", source);

        assertThat(owner.get("big")).isEqualTo(Map.of("name", "n" + key));
        assertThat(owner.get("bigs")).isEqualTo(List.of(Map.of("name", "n" + key)));
        assertThat(owner.get("bigChilds")).isEqualTo(List.of(Map.of("name", "c" + key)));
        assertThat(RECEIVED).containsOnly(key);
    }

    @Test
    @DisplayName("GIVEN large unsigned keys WHEN enriched SHOULD join them")
    void given_largeKeys_when_enriched_should_join() {
        int signed = Integer.parseUnsignedInt("3000000000");
        Map<String, Object> source = source("Owner", Map.of("id", signed, "item_id", signed), "item_ids", signed);

        EnrichResult result = enricher.enrich(
                        enricher.plan(type("Owner"))
                                .join("item", i -> i.select("name"))
                                .join("items", i -> i.select("name"))
                                .join("childs", c -> c.select("name"))
                                .build(),
                        List.of(source),
                        new Metadata())
                .block();

        assertThat(result.failures()).isEmpty();
        Map<?, ?> item = (Map<?, ?>) result.items().get(0);
        assertThat(item.get("item")).isEqualTo(Map.of("name", "n3000000000"));
        assertThat(item.get("items")).isEqualTo(List.of(Map.of("name", "n3000000000")));
        assertThat(item.get("childs")).isEqualTo(List.of(Map.of("name", "c3000000000")));
    }

    @Test
    @DisplayName("GIVEN a client's representation key WHEN loaded SHOULD match a large value and refuse -1")
    void given_clientKey_when_loaded_should_matchLargeAndRefuseNegative() {
        BatchOutcome large = pipeline.loadOutcome("Item", List.of("3000000000"), new Metadata())
                .block();
        assertThat(large.entities()).containsOnlyKeys("3000000000");

        RECEIVED.clear();
        BatchOutcome negative =
                pipeline.loadOutcome("Item", List.of("-1"), new Metadata()).block();
        assertThat(negative.hasFailures()).isTrue();
        assertThat(RECEIVED).isEmpty();
    }

    @Test
    @DisplayName("GIVEN a negative signed key WHEN loaded SHOULD stay negative")
    void given_signedKey_when_loaded_should_stayNegative() {
        Map<String, Object> source = source("Owner", Map.of("neg_id", -5L), null, null);

        Map<String, Object> owner = query("{ owner { neg { name } } }", "owner", source);

        assertThat(owner.get("neg")).isEqualTo(Map.of("name", "n-5"));
        assertThat(RECEIVED).containsOnly("-5");
    }

    @ParameterizedTest
    @CsvSource({
        "UINT32, -1, 4294967295",
        "FIXED32, -2147483648, 2147483648",
        "UINT64, -1, 18446744073709551615",
        "FIXED64, -1, 18446744073709551615",
        "INT32, -5, -5",
        "INT64, -5, -5",
        "SFIXED64, -5, -5"
    })
    @DisplayName("GIVEN a negative Java number WHEN written as a key SHOULD be unsigned only for unsigned fields")
    void given_negativeNumber_when_written_should_followFieldType(
            FieldDescriptor.Type type, int value, String expected) {
        assertThat(GrpcRelationshipDataFetcher.keyString(value, type)).isEqualTo(expected);
        assertThat(GrpcRelationshipDataFetcher.keyString((long) value, type)).isEqualTo(expected);
    }

    // ── helpers ──────────────────────────────────────────────────────────────

    /** The map a response of {@code typeName} decodes to. */
    private static Map<String, Object> source(
            String typeName, Map<String, Object> fields, String repeated, Object element) {
        Descriptor type = type(typeName);
        DynamicMessage.Builder message = DynamicMessage.newBuilder(type);
        fields.forEach((name, value) -> message.setField(type.findFieldByName(name), value));
        if (repeated != null) message.addRepeatedField(type.findFieldByName(repeated), element);
        return ProtoMapConverter.dynamicToMap(message.build());
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> query(String query, String root, Map<String, Object> source) {
        DataLoaderRegistry registry = new DataLoaderRegistry();
        for (String name : pipeline.types()) {
            MappedBatchLoader<String, Object> batch =
                    keys -> pipeline.loadOutcome(name, new ArrayList<>(keys), new Metadata())
                            .map(o -> {
                                assertThat(o.failures()).isEmpty();
                                return new LinkedHashMap<String, Object>(o.entities());
                            })
                            .map(m -> (Map<String, Object>) m)
                            .toFuture();
            registry.register(name, DataLoaderFactory.newMappedDataLoader(batch));
        }
        for (String name : pipeline.groupedNames()) {
            MappedBatchLoader<String, Object> batch =
                    keys -> pipeline.loadGrouped(name, new ArrayList<>(keys), new Metadata())
                            .map(o -> {
                                assertThat(o.failures()).isEmpty();
                                return (Map<String, Object>) new LinkedHashMap<String, Object>(o.groups());
                            })
                            .toFuture();
            registry.register(name, DataLoaderFactory.newMappedDataLoader(batch));
        }
        ExecutionResult result = graphQl.execute(ExecutionInput.newExecutionInput()
                .query(query)
                .graphQLContext(Map.of("source", source))
                .dataLoaderRegistry(registry)
                .build());
        assertThat(result.getErrors()).isEmpty();
        return (Map<String, Object>) ((Map<String, Object>) result.getData()).get(root);
    }

    private static Descriptor type(String name) {
        return FILE.findMessageTypeByName(name);
    }

    // ── backend ──────────────────────────────────────────────────────────────

    private static ServerServiceDefinition service() {
        return ServerServiceDefinition.builder("u.Backend")
                .addMethod(method("ItemsByIds", "Ids32", "Items"), byId("Ids32", "Items", "Item"))
                .addMethod(method("BigsByIds", "Ids64", "Bigs"), byId("Ids64", "Bigs", "Big"))
                .addMethod(method("NegsByIds", "IdsSigned", "Negs"), byId("IdsSigned", "Negs", "Neg"))
                .addMethod(method("ChildsByOwners", "Ids32", "Childs"), byOwner("Ids32", "Childs", "Child"))
                .addMethod(method("BigChildsByOwners", "Ids64", "BigChilds"), byOwner("Ids64", "BigChilds", "BigChild"))
                .build();
    }

    private static io.grpc.MethodDescriptor<DynamicMessage, DynamicMessage> method(String name, String in, String out) {
        return io.grpc.MethodDescriptor.<DynamicMessage, DynamicMessage>newBuilder()
                .setType(io.grpc.MethodDescriptor.MethodType.UNARY)
                .setFullMethodName("u.Backend/" + name)
                .setRequestMarshaller(DynamicMessageMarshaller.forDescriptor(type(in)))
                .setResponseMarshaller(DynamicMessageMarshaller.forDescriptor(type(out)))
                .build();
    }

    private static io.grpc.ServerCallHandler<DynamicMessage, DynamicMessage> byId(
            String in, String out, String entity) {
        return handler(in, out, entity, "id", "n");
    }

    private static io.grpc.ServerCallHandler<DynamicMessage, DynamicMessage> byOwner(
            String in, String out, String entity) {
        return handler(in, out, entity, "owner_id", "c");
    }

    private static io.grpc.ServerCallHandler<DynamicMessage, DynamicMessage> handler(
            String in, String out, String entity, String keyField, String prefix) {
        return ServerCalls.asyncUnaryCall((request, observer) -> {
            FieldDescriptor ids = type(in).findFieldByName("ids");
            DynamicMessage.Builder reply = DynamicMessage.newBuilder(type(out));
            for (Object id : (List<?>) request.getField(ids)) {
                String text = switch (ids.getType()) {
                    case UINT32 -> Integer.toUnsignedString((Integer) id);
                    case UINT64 -> Long.toUnsignedString((Long) id);
                    default -> id.toString();
                };
                RECEIVED.add(text);
                Descriptor entityType = type(entity);
                reply.addRepeatedField(
                        type(out).findFieldByName("items"),
                        DynamicMessage.newBuilder(entityType)
                                .setField(entityType.findFieldByName(keyField), id)
                                .setField(entityType.findFieldByName("name"), prefix + text)
                                .build());
            }
            observer.onNext(reply.build());
            observer.onCompleted();
        });
    }

    // ── descriptor ───────────────────────────────────────────────────────────

    private static FileDescriptor buildFile() {
        var uint32 = FieldDescriptorProto.Type.TYPE_UINT32;
        var uint64 = FieldDescriptorProto.Type.TYPE_UINT64;
        var int64 = FieldDescriptorProto.Type.TYPE_INT64;
        var string = FieldDescriptorProto.Type.TYPE_STRING;
        FileDescriptorProto.Builder file = FileDescriptorProto.newBuilder()
                .setName("u/unsigned.proto")
                .setSyntax("proto3")
                .setPackage("u")
                .addDependency("shiguchi/graphql.proto")
                .addMessageType(message(
                        "Owner",
                        field("id", 1, uint32).setOptions(many("Child")),
                        field("item_id", 2, uint32).setJsonName("itemId").setOptions(resolves("Item")),
                        repeated("item_ids", 3, uint32).setJsonName("itemIds").setOptions(resolves("Item")),
                        field("neg_id", 4, int64).setJsonName("negId").setOptions(resolves("Neg"))))
                .addMessageType(message(
                        "BigOwner",
                        field("id", 1, uint64).setOptions(many("BigChild")),
                        field("big_id", 2, uint64).setJsonName("bigId").setOptions(resolves("Big")),
                        repeated("big_ids", 3, uint64).setJsonName("bigIds").setOptions(resolves("Big"))))
                .addMessageType(message("Item", field("id", 1, uint32), field("name", 2, string)))
                .addMessageType(message("Big", field("id", 1, uint64), field("name", 2, string)))
                .addMessageType(message("Neg", field("id", 1, int64), field("name", 2, string)))
                .addMessageType(
                        message("Child", field("owner_id", 1, uint32).setJsonName("ownerId"), field("name", 2, string)))
                .addMessageType(message(
                        "BigChild", field("owner_id", 1, uint64).setJsonName("ownerId"), field("name", 2, string)))
                .addMessageType(message("Ids32", repeated("ids", 1, uint32)))
                .addMessageType(message("Ids64", repeated("ids", 1, uint64)))
                .addMessageType(message("IdsSigned", repeated("ids", 1, int64)));
        for (String entity : List.of("Item", "Big", "Neg", "Child", "BigChild")) {
            file.addMessageType(message(
                    entity + "s",
                    repeated("items", 1, FieldDescriptorProto.Type.TYPE_MESSAGE).setTypeName(".u." + entity)));
        }
        file.addService(ServiceDescriptorProto.newBuilder()
                .setName("Backend")
                .addMethod(loader("ItemsByIds", "Ids32", "Items", "Item", ""))
                .addMethod(loader("BigsByIds", "Ids64", "Bigs", "Big", ""))
                .addMethod(loader("NegsByIds", "IdsSigned", "Negs", "Neg", ""))
                .addMethod(loader("ChildsByOwners", "Ids32", "Childs", "Child", "owner_id"))
                .addMethod(loader("BigChildsByOwners", "Ids64", "BigChilds", "BigChild", "owner_id")));
        try {
            return FileDescriptor.buildFrom(file.build(), new FileDescriptor[] {GraphQlProto.getDescriptor()});
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static DescriptorProto message(String name, FieldDescriptorProto.Builder... fields) {
        DescriptorProto.Builder message = DescriptorProto.newBuilder().setName(name);
        for (FieldDescriptorProto.Builder f : fields) message.addField(f);
        return message.build();
    }

    private static FieldDescriptorProto.Builder field(String name, int number, FieldDescriptorProto.Type type) {
        return FieldDescriptorProto.newBuilder()
                .setName(name)
                .setNumber(number)
                .setType(type)
                .setLabel(FieldDescriptorProto.Label.LABEL_OPTIONAL);
    }

    private static FieldDescriptorProto.Builder repeated(String name, int number, FieldDescriptorProto.Type type) {
        return field(name, number, type).setLabel(FieldDescriptorProto.Label.LABEL_REPEATED);
    }

    private static FieldOptions resolves(String type) {
        return FieldOptions.newBuilder()
                .setExtension(
                        GraphQlProto.field,
                        FieldRule.newBuilder().addResolvesType(type).build())
                .build();
    }

    private static FieldOptions many(String type) {
        return FieldOptions.newBuilder()
                .setExtension(
                        GraphQlProto.field,
                        FieldRule.newBuilder()
                                .setResolvesMany(
                                        ResolvesMany.newBuilder().setType(type).setLoader("owner_id"))
                                .build())
                .build();
    }

    private static MethodDescriptorProto.Builder loader(
            String name, String in, String out, String entity, String groupBy) {
        GraphQlRule rule = GraphQlRule.newBuilder()
                .setName(Character.toLowerCase(name.charAt(0)) + name.substring(1))
                .setType(Op.QUERY)
                .setLoaderFor(entity)
                .setLoaderIdsField("ids")
                .setLoaderResultField("items")
                .setGroupBy(groupBy)
                .build();
        return MethodDescriptorProto.newBuilder()
                .setName(name)
                .setInputType(".u." + in)
                .setOutputType(".u." + out)
                .setOptions(MethodOptions.newBuilder().setExtension(GraphQlProto.graphql, rule));
    }
}
