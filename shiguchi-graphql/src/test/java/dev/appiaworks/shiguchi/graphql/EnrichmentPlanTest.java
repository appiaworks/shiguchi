package dev.appiaworks.shiguchi.graphql;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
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
import com.google.protobuf.Descriptors.FileDescriptor;
import com.google.protobuf.DynamicMessage;
import dev.appiaworks.protobuf.extras.ProtoJson;
import dev.appiaworks.protobuf.extras.serde.WireJsonTranscoder;
import dev.appiaworks.shiguchi.config.DataLoaderConfig;
import dev.appiaworks.shiguchi.config.GatewayMode;
import dev.appiaworks.shiguchi.config.GatewayProperties;
import dev.appiaworks.shiguchi.config.ServiceDefinition;
import dev.appiaworks.shiguchi.gateway.GrpcMetadataPopulator;
import dev.appiaworks.shiguchi.graphql.GraphQlSchemaBuilder.Relationship;
import dev.appiaworks.shiguchi.graphql.scalars.GatewayDateTimeScalar;
import dev.appiaworks.shiguchi.graphql.scalars.VoidScalar;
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
import dev.appiaworks.shiguchi.serde.DynamicSerializerFactory;
import dev.appiaworks.shiguchi.serde.SerdeSelector;
import dev.appiaworks.shiguchi.serde.StaticSerdeDetector;
import graphql.ExecutionInput;
import graphql.ExecutionResult;
import graphql.GraphQL;
import graphql.GraphQLContext;
import graphql.GraphQLError;
import graphql.schema.DataFetcher;
import graphql.schema.FieldCoordinates;
import graphql.schema.GraphQLCodeRegistry;
import graphql.schema.GraphQLScalarType;
import graphql.schema.GraphQLSchema;
import graphql.schema.idl.RuntimeWiring;
import graphql.schema.idl.SchemaGenerator;
import graphql.schema.idl.SchemaParser;
import graphql.schema.idl.TypeDefinitionRegistry;
import io.grpc.ManagedChannel;
import io.grpc.ManagedChannelBuilder;
import io.grpc.Metadata;
import io.grpc.MethodDescriptor.MethodType;
import io.grpc.Server;
import io.grpc.ServerBuilder;
import io.grpc.ServerCall;
import io.grpc.ServerCallHandler;
import io.grpc.ServerInterceptor;
import io.grpc.ServerInterceptors;
import io.grpc.ServerServiceDefinition;
import io.grpc.Status;
import io.grpc.stub.ServerCalls;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.dataloader.DataLoader;
import org.dataloader.DataLoaderFactory;
import org.dataloader.DataLoaderOptions;
import org.dataloader.DataLoaderRegistry;
import org.dataloader.MappedBatchLoaderWithContext;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import reactor.core.publisher.Mono;

/**
 * A programmatic enrichment plan (no GraphQL parse or execution) on the shared loader pipeline,
 * compared with graphql-java over the same loaders, data and in-process gRPC backend.
 */
@DisplayName("EnrichmentPlan: programmatic enrichment over the GraphQL loaders")
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class EnrichmentPlanTest {

    static final String ITEMS = "enrich.items";

    private static final FileDescriptor FILE = buildFile();
    private static final Descriptor AUTHOR = FILE.findMessageTypeByName("Author");
    private static final Descriptor AUTHORS = FILE.findMessageTypeByName("Authors");
    private static final Descriptor AUTHOR_IDS = FILE.findMessageTypeByName("AuthorIds");
    private static final Descriptor LIST_REQUEST = FILE.findMessageTypeByName("ListRequest");
    private static final Descriptor BOOK = FILE.findMessageTypeByName("Book");
    private static final Descriptor BOOKS = FILE.findMessageTypeByName("Books");
    private static final Descriptor BOOKS_REQUEST = FILE.findMessageTypeByName("BooksRequest");
    private static final List<List<String>> BOOK_CALLS = new CopyOnWriteArrayList<>();
    private static final List<List<String>> AUTHOR_CALLS = new CopyOnWriteArrayList<>();
    private static final List<List<String>> PUBLISHER_CALLS = new CopyOnWriteArrayList<>();
    private static final Descriptor PUBLISHER = FILE.findMessageTypeByName("Publisher");
    private static final Descriptor PUBLISHERS = FILE.findMessageTypeByName("Publishers");
    private static final Descriptor PUBLISHER_IDS = FILE.findMessageTypeByName("PublisherIds");
    /** Publisher of each author id, as the backend returns it; a test may move an author. */
    private static final Map<String, String> PUBLISHER_OF = new java.util.concurrent.ConcurrentHashMap<>();
    /** Name of each publisher id, as the backend returns it; a test may rename one. */
    private static final Map<String, String> PUBLISHER_NAME = new java.util.concurrent.ConcurrentHashMap<>();

    private static final List<Map<String, String>> BOOK_HEADERS = new CopyOnWriteArrayList<>();
    private static final Metadata.Key<String> AUTH = Metadata.Key.of("authorization", Metadata.ASCII_STRING_MARSHALLER);
    private static final Metadata.Key<String> PRINCIPAL =
            Metadata.Key.of("x-principal", Metadata.ASCII_STRING_MARSHALLER);
    private static final String BAD = "author-666";

    private static Server backend;
    private static Path pbFile;
    private static Baseline gql; // max-batch-size 0, no error cap (like PlainEngine)
    private static Baseline gqlCapped50; // max-batch-size 50 + the production per-request error cap
    private static EnrichmentExecutor
            executor; // plan engine over gql's pipeline (max-batch-size 0: no double chunking)

    @BeforeAll
    static void start() throws Exception {
        backend = startBackend();
        pbFile = writeDescriptorSet();
        gql = Baseline.build(pbFile, backend.getPort(), 0, false);
        gqlCapped50 = Baseline.build(pbFile, backend.getPort(), 50, true);
        executor = new EnrichmentExecutor(EnrichmentExecutor.Loaders.of(gql.pipeline));
    }

    @AfterAll
    static void stop() throws Exception {
        for (Baseline b : new Baseline[] {gql, gqlCapped50}) if (b != null) b.channel.shutdownNow();
        if (backend != null) backend.shutdownNow();
        if (pbFile != null) Files.deleteIfExists(pbFile);
    }

    @BeforeEach
    void reset() {
        BOOK_CALLS.clear();
        AUTHOR_CALLS.clear();
        PUBLISHER_CALLS.clear();
        BOOK_HEADERS.clear();
        PUBLISHER_OF.clear();
        PUBLISHER_NAME.clear();
    }

    // ================================================================== tests

    @Test
    @Order(1)
    @DisplayName("GIVEN the same batch WHEN enriched by plan and by GraphQL SHOULD give identical maps (2 levels)")
    void given_batch_when_planAndGraphQl_should_beIdentical() {
        List<Map<String, Object>> items = new ArrayList<>();
        for (int i = 0; i < 12; i++) items.add(map(author(1 + (i % 7)))); // n%4==0 -> no books
        items.add(map(DynamicMessage.newBuilder(AUTHOR).build())); // unset id -> "" from ProtoJson

        EnrichmentPlan plan = EnrichmentPlan.of(AUTHOR)
                .include("id", "name")
                .join("books", b -> b.include("id", "title"))
                .build();
        EnrichResult viaPlan = executor.enrich(plan, items, md("t")).block();
        List<Map<String, Object>> viaGql = gql.data("{ enrichAuthors { id name books { id title } } }", items, "t");
        assertThat(viaPlan.failures()).isEmpty();
        assertThat(viaPlan.items()).isEqualTo(viaGql);
        assertThat(viaPlan.items().toString()).isEqualTo(viaGql.toString()); // key order too

        // second level: Book.author resolved by id (resolves_type Author, loader_for Author)
        EnrichmentPlan nested = EnrichmentPlan.of(AUTHOR)
                .include("id")
                .join("books", b -> b.include("id", "title").join("author", a -> a.include("name")))
                .build();
        BOOK_CALLS.clear();
        AUTHOR_CALLS.clear();
        EnrichResult viaPlan2 = executor.enrich(nested, items, md("t")).block();
        assertThat(BOOK_CALLS).hasSize(1);
        assertThat(AUTHOR_CALLS).hasSize(1);
        List<Map<String, Object>> viaGql2 =
                gql.data("{ enrichAuthors { id books { id title author { name } } } }", items, "t");
        assertThat(viaPlan2.items()).isEqualTo(viaGql2);
        assertThat(viaPlan2.items().toString()).isEqualTo(viaGql2.toString());
    }

    @Test
    @Order(2)
    @DisplayName(
            "GIVEN duplicate keys WHEN enriched SHOULD make one deduped call per join, ceil(distinct/maxBatch) with maxBatch")
    void given_duplicates_when_enriched_should_batch() {
        List<Map<String, Object>> items = new ArrayList<>();
        for (int i = 0; i < 40; i++) items.add(map(author(1 + (i % 5))));
        executor.enrich(
                        EnrichmentPlan.of(AUTHOR)
                                .include("id")
                                .join("books", b -> b.include("id"))
                                .build(),
                        items,
                        md("t"))
                .block();
        assertThat(BOOK_CALLS).hasSize(1);
        assertThat(BOOK_CALLS.get(0)).containsExactly("author-1", "author-2", "author-3", "author-4", "author-5");

        BOOK_CALLS.clear();
        executor.enrich(
                        EnrichmentPlan.of(AUTHOR)
                                .include("id")
                                .join("books", b -> b.include("id"))
                                .maxBatch(2)
                                .build(),
                        items,
                        md("t"))
                .block();
        assertThat(BOOK_CALLS).hasSize(3); // ceil(5/2)
        assertThat(BOOK_CALLS.stream().mapToInt(List::size).sum()).isEqualTo(5);
    }

    @Test
    @Order(3)
    @DisplayName("GIVEN a per-key failure WHEN enriched SHOULD fail exactly the items holding that key, at their index")
    void given_perKeyFailure_when_enriched_should_failOnlyAffectedItems() {
        // (a) custom by-id loader that reports a per-key failure; 10 000 items, 100 distinct, 1 bad key
        BatchOutcome.Loader extra = (keys, md) -> {
            Map<String, Map<String, Object>> found = new LinkedHashMap<>();
            Map<String, Throwable> failed = new LinkedHashMap<>();
            for (String k : keys) {
                if (k.equals(BAD)) failed.put(k, new IllegalStateException("no bio for " + k));
                else found.put(k, Map.of("id", k, "bio", "bio of " + k));
            }
            return Mono.just(new BatchOutcome(found, failed));
        };
        List<Map<String, Object>> items = errorBatch();
        EnrichmentPlan plan = EnrichmentPlan.of(AUTHOR)
                .include("id", "name")
                .joinWith("extra", extra, "id")
                .build();
        EnrichResult r = executor.enrich(plan, items, md("t")).block();
        Set<Integer> expected = new HashSet<>();
        for (int i = 0; i < items.size(); i++) if (BAD.equals(items.get(i).get("id"))) expected.add(i);
        assertThat(expected).hasSize(100);
        assertThat(r.failures().keySet()).isEqualTo(expected);
        assertThat(r.items().get(99).get("extra")).isNull();
        assertThat(r.items().get(98).get("extra")).isEqualTo(Map.of("id", "author-99", "bio", "bio of author-99"));

        // (b) 4 items, gRPC backend fails any call carrying BAD, maxBatch=1 isolates it
        List<Map<String, Object>> small = List.of(map(author(1)), map(author(BAD)), map(author(2)), map(author(BAD)));
        EnrichResult s = executor.enrich(
                        EnrichmentPlan.of(AUTHOR)
                                .include("id")
                                .join("books", b -> b.include("id"))
                                .maxBatch(1)
                                .build(),
                        small,
                        md("t"))
                .block();
        assertThat(s.failures().keySet()).containsExactly(1, 3);
        assertThat(s.items().get(1).get("books")).isNull();
        assertThat((List<?>) s.items().get(0).get("books")).hasSize(1);

        // (b2) a failure at depth 2 maps to the root index once (children of one key share an owner bag)
        BatchOutcome.Loader failing3 = (keys, md) -> {
            Map<String, Map<String, Object>> found = new LinkedHashMap<>();
            Map<String, Throwable> failed = new LinkedHashMap<>();
            for (String k : keys) {
                if (k.equals("author-3")) failed.put(k, new IllegalStateException("x for " + k));
                else found.put(k, Map.of("k", k));
            }
            return Mono.just(new BatchOutcome(found, failed));
        };
        List<Map<String, Object>> deep = List.of(map(author(3)), map(author(1)), map(author(3)), map(author(7)));
        EnrichResult d = executor.enrich(
                        EnrichmentPlan.of(AUTHOR)
                                .include("id")
                                .join("books", b -> b.include("id").joinWith("x", failing3, "authorId"))
                                .build(),
                        deep,
                        md("t"))
                .block();
        assertThat(d.failures().keySet()).containsExactly(0, 2);
        assertThat(d.failures().get(0)).hasSize(1);
        assertThat(d.failures().get(2)).hasSize(1);
        assertThat(((EnrichmentException) d.failures().get(0).get(0)).path()).isEqualTo("Author.books.x");

        // (c) whole-chunk failure, 10 000 items/100 distinct, chunk 50: plan vs GraphQL (production cap copy)
        EnrichResult c = executor.enrich(
                        EnrichmentPlan.of(AUTHOR)
                                .include("id", "name")
                                .join("books", b -> b.include("id", "title"))
                                .maxBatch(50)
                                .build(),
                        items,
                        md("t"))
                .block();
        long planNullBooks =
                c.items().stream().filter(m -> m.get("books") == null).count();
        ExecutionResult g = gqlCapped50.execute("{ enrichAuthors { id name books { id title } } }", items, "t");
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> gItems =
                (List<Map<String, Object>>) ((Map<String, Object>) g.getData()).get("enrichAuthors");
        Set<Integer> gErrIdx = new HashSet<>();
        for (GraphQLError e : g.getErrors()) gErrIdx.add((Integer) e.getPath().get(1));
        long gNullBooks = gItems.stream().filter(m -> m.get("books") == null).count();
        // items of failed keys that GraphQL resolved to [] silently: plan says failed, GraphQL has no error
        long silent = 0;
        for (int idx : c.failures().keySet()) {
            if (!gErrIdx.contains(idx) && gItems.get(idx).get("books") instanceof List<?> l && l.isEmpty()) silent++;
        }
        assertThat(silent)
                .as("failed keys GraphQL resolved to [] without an error")
                .isZero();
        assertThat(c.failures()).hasSize(5000);
        assertThat(planNullBooks).isEqualTo(5000);
    }

    @Test
    @Order(4)
    @DisplayName("GIVEN an item with an unset id WHEN enriched SHOULD not call the backend with a blank key")
    void given_blankKey_when_enriched_should_skip() {
        List<Map<String, Object>> items =
                List.of(map(DynamicMessage.newBuilder(AUTHOR).build()), map(author(3)));
        assertThat(items.get(0).get("id")).isEqualTo("");
        EnrichResult r = executor.enrich(
                        EnrichmentPlan.of(AUTHOR)
                                .include("id")
                                .join("books", b -> b.include("id"))
                                .build(),
                        items,
                        md("t"))
                .block();
        assertThat(BOOK_CALLS).hasSize(1);
        assertThat(BOOK_CALLS.get(0)).containsExactly("author-3");
        assertThat(r.items().get(0).get("books")).isEqualTo(List.of());
        assertThat(r.failures()).isEmpty();

        // FAIL policy: the item gets an error instead
        EnrichResult f = executor.enrich(
                        EnrichmentPlan.of(AUTHOR)
                                .include("id")
                                .join("books", b -> b.include("id"))
                                .onMissingKey(EnrichmentPlan.MissingKey.FAIL)
                                .build(),
                        items,
                        md("t"))
                .block();
        assertThat(f.failures().keySet()).containsExactly(0);

        BOOK_CALLS.clear();
        gql.data("{ enrichAuthors { id books { id } } }", items, "t");
        assertThat(BOOK_CALLS).containsExactly(List.of("author-3")); // GraphQL skips the blank key too
    }

    @Test
    @Order(5)
    @DisplayName("GIVEN a typo or an unknown join WHEN built SHOULD throw at build()")
    void given_typo_when_built_should_throw() {
        assertThatThrownBy(() -> EnrichmentPlan.of(AUTHOR).include("nmae").build())
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("nmae");
        assertThatThrownBy(() -> EnrichmentPlan.of(AUTHOR)
                        .join("bookz", b -> b.include("id"))
                        .build())
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("books");
        assertThatThrownBy(() -> EnrichmentPlan.of(AUTHOR)
                        .join("books", b -> b.include("titel"))
                        .build())
                .hasMessageContaining("Book.titel");
        assertThatThrownBy(() -> EnrichmentPlan.of(AUTHOR)
                        .joinWith("x", (k, m) -> Mono.just(Map.of()), "nope")
                        .build())
                .hasMessageContaining("nope");
        // proto spelling is accepted and normalised
        EnrichmentPlan p = EnrichmentPlan.of(AUTHOR)
                .join("books", b -> b.include("author_id"))
                .build();
        assertThat(p.joins().get(0).child().includes()).containsExactly("authorId");
    }

    @Test
    @Order(6)
    @DisplayName("GIVEN a service token WHEN enriched by plan SHOULD reach the backend as metadata")
    void given_token_when_enriched_should_forwardMetadata() {
        executor.enrich(
                        EnrichmentPlan.of(AUTHOR)
                                .include("id")
                                .join("books", b -> b.include("id"))
                                .build(),
                        List.of(author(1), author(2)), // proto messages as input
                        md("svc-token-123"))
                .block();
        assertThat(BOOK_HEADERS).hasSize(1);
        assertThat(BOOK_HEADERS.get(0)).containsEntry("authorization", "Bearer svc-token-123");
        assertThat(BOOK_HEADERS.get(0)).containsEntry("x-principal", "svc");
    }

    @Test
    @Order(8)
    @DisplayName("GIVEN a GraphQL selection WHEN converted with the Parser only SHOULD give the same plan and output")
    void given_selection_when_converted_should_matchPlan() {
        EnrichmentPlan fromSel = EnrichmentPlan.fromSelection(AUTHOR, "{ id name books { id title author { name } } }");
        EnrichmentPlan built = EnrichmentPlan.of(AUTHOR)
                .include("id", "name")
                .join("books", b -> b.include("id", "title").join("author", a -> a.include("name")))
                .build();
        assertThat(fromSel.toString()).isEqualTo(built.toString());
        List<Map<String, Object>> items = List.of(map(author(1)), map(author(3)), map(author(7)));
        assertThat(executor.enrich(fromSel, items, md("t")).block().items())
                .isEqualTo(gql.data("{ enrichAuthors { id name books { id title author { name } } } }", items, "t"));
    }

    static final class Baseline {
        final GraphQL graphQl;
        final BatchLoaderPipeline pipeline;
        final GrpcMetadataPopulator populator;
        final ManagedChannel channel;
        final Set<String> byIdNames;
        final Set<String> groupedNames;
        final EnrichmentExecutor.Loaders loaders;
        final boolean cap;

        Baseline(
                GraphQL g,
                BatchLoaderPipeline p,
                GrpcMetadataPopulator pop,
                ManagedChannel c,
                EnrichmentExecutor.Loaders l,
                boolean cap) {
            this.graphQl = g;
            this.pipeline = p;
            this.populator = pop;
            this.channel = c;
            this.byIdNames = p.types();
            this.groupedNames = p.groupedNames();
            this.loaders = l;
            this.cap = cap;
        }

        Baseline withLoaders(EnrichmentExecutor.Loaders other) {
            return new Baseline(graphQl, pipeline, populator, channel, other, cap);
        }

        static Baseline build(Path pb, int port, int maxBatchSize, boolean cap) throws Exception {
            GatewayProperties props = new GatewayProperties();
            props.getGraphql().getDataLoader().setMaxBatchSize(maxBatchSize);
            ServiceDefinition svc = new ServiceDefinition();
            svc.setName("library");
            svc.setMode(GatewayMode.PB_FILE);
            svc.setPbDescriptorPath(pb.toString());
            svc.setHost("localhost");
            svc.setPort(port);
            props.setServices(new ArrayList<>(List.of(svc)));

            GrpcRouteRegistry registry = new GrpcRouteRegistry();
            ManagedChannel channel = ManagedChannelBuilder.forAddress("localhost", port)
                    .usePlaintext()
                    .intercept(dev.appiaworks.shiguchi.grpc.GrpcCallContext.INTERCEPTOR)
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
                            new DynamicSerializerFactory(),
                            channels,
                            new MergeSpecResolver(props, List.of(), registry))
                    .load();
            ReactiveGrpcDispatcher dispatcher = new ReactiveGrpcDispatcher(
                    new GrpcRequestBuilder(),
                    new SerdeSelector(new StaticSerdeDetector(), serde),
                    descriptors,
                    new WireJsonTranscoder(),
                    props);
            GrpcBatchDataLoaderRegistrar grpcLoaders = new GrpcBatchDataLoaderRegistrar(registry, dispatcher, props);
            grpcLoaders.scan();
            DataLoaderConfig dlConfig = props.getGraphql().getDataLoader();
            BatchLoaderPipeline pipeline = new BatchLoaderPipeline(grpcLoaders, null, dlConfig, List.of());

            GraphQlContributor enrich = new GraphQlContributor() {
                @Override
                public void contributeSchema(Schema schema) {
                    String author = schema.objectType(AUTHOR);
                    schema.type("EnrichRoot", "extend type Query { enrichAuthors: [" + author + "] }");
                }

                @Override
                public void contributeDataFetchers(GraphQLCodeRegistry.Builder code) {
                    code.dataFetcher(FieldCoordinates.coordinates("Query", "enrichAuthors"), (DataFetcher<Object>)
                            env -> env.getGraphQlContext().get(ITEMS));
                }
            };
            GraphQlSchemaBuilder schemaBuilder = new GraphQlSchemaBuilder(
                    registry, new RelayConnectionTransformer(), new GraphQlPaginationArgInjector(), props);
            schemaBuilder.setContributors(List.of(enrich));
            schemaBuilder.build();
            String sdl = schemaBuilder.getGeneratedSdl();
            TypeDefinitionRegistry types = new SchemaParser().parse(sdl);
            GraphQLCodeRegistry.Builder code = GraphQLCodeRegistry.newCodeRegistry();
            enrich.contributeDataFetchers(code);
            for (Relationship rel : schemaBuilder.getRelationships()) {
                code.dataFetcher(
                        FieldCoordinates.coordinates(rel.parentType(), rel.fieldName()),
                        new GrpcRelationshipDataFetcher(
                                rel.idJsonName(), rel.loaderName(), dlConfig.getOnError(), rel.many(), rel.idList()));
            }
            RuntimeWiring.Builder wiring = RuntimeWiring.newRuntimeWiring().codeRegistry(code);
            new dev.appiaworks.shiguchi.graphql.scalars.GatewayJsonScalar().addScalar(wiring);
            new dev.appiaworks.shiguchi.graphql.scalars.GatewayGoogleTypeScalars().addScalars(wiring);
            new GatewayDateTimeScalar().addScalar(wiring);
            wiring.scalar(GraphQLScalarType.newScalar()
                    .name("Void")
                    .coercing(new VoidScalar())
                    .build());
            GraphQLSchema schema = new SchemaGenerator().makeExecutableSchema(types, wiring.build());
            return new Baseline(
                    GraphQL.newGraphQL(schema).build(),
                    pipeline,
                    new GrpcMetadataPopulator(props),
                    channel,
                    EnrichmentExecutor.Loaders.of(pipeline),
                    cap);
        }

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> data(String query, List<Map<String, Object>> items, String token) {
            ExecutionResult r = execute(query, items, token);
            assertThat(r.getErrors()).as(String.valueOf(r.getErrors())).isEmpty();
            return (List<Map<String, Object>>) ((Map<String, Object>) r.getData()).get("enrichAuthors");
        }

        ExecutionResult execute(String query, List<Map<String, Object>> items, String serviceToken) {
            ExecutionInput input = ExecutionInput.newExecutionInput()
                    .query(query)
                    .graphQLContext(Map.of(ITEMS, items, ConnectionInitAuthInterceptor.TOKEN_CONTEXT_KEY, serviceToken))
                    .build();
            GraphQLContext ctx = input.getGraphQLContext();
            DataLoaderRegistry registry = new DataLoaderRegistry();
            DataLoaderOptions options = DataLoaderOptions.newOptions()
                    .setBatchLoaderContextProvider(() -> ctx)
                    .build();
            for (String type : byIdNames) {
                registry.register(
                        type,
                        loader(
                                options,
                                (keys, md) -> loaders.byId(type, keys, md, 0)
                                        .map(o -> resolve(type, o.entities(), o.failures(), ctx))));
            }
            for (String name : groupedNames) {
                registry.register(
                        name,
                        loader(
                                options,
                                (keys, md) -> loaders.grouped(name, keys, md, 0)
                                        .map(o -> resolve(name, o.groups(), o.failures(), ctx))));
            }
            return graphQl.execute(input.transform(b -> b.dataLoaderRegistry(registry)));
        }

        interface Load {
            Mono<Map<String, Object>> apply(List<String> keys, Metadata md);
        }

        private DataLoader<String, Object> loader(DataLoaderOptions options, Load load) {
            MappedBatchLoaderWithContext<String, Object> batch = (keys, env) -> {
                GraphQLContext c = env.getContext();
                return GraphQlMetadata.build(c, populator)
                        .flatMap(md -> load.apply(new ArrayList<>(keys), md))
                        .toFuture();
            };
            return DataLoaderFactory.newMappedDataLoader(batch, options);
        }

        /** COPY of GrpcDataLoaderRegistryFactory.resolve (on-error ERROR) when cap; else no cap. */
        private Map<String, Object> resolve(
                String type, Map<String, ?> values, Map<String, Throwable> failures, GraphQLContext ctx) {
            Map<String, Object> result = new LinkedHashMap<>(values);
            if (failures.isEmpty()) return result;
            if (!cap) {
                result.putAll(failures);
                return result;
            }
            AtomicInteger counter = ctx.computeIfAbsent("spike.failed." + type, k -> new AtomicInteger());
            int overCap =
                    Math.max(0, counter.get() + failures.size() - GrpcDataLoaderRegistryFactory.MAX_ERRORS_PER_LOADER);
            overCap = Math.min(overCap, failures.size());
            int listed = failures.size() - overCap;
            boolean summarised = false;
            int index = 0;
            for (Map.Entry<String, Throwable> f : failures.entrySet()) {
                if (index++ < listed) result.put(f.getKey(), f.getValue());
                else if (!summarised) {
                    summarised = true;
                    result.put(f.getKey(), new BatchFailureSummary(type, overCap - 1, f.getValue()));
                } else result.put(f.getKey(), BatchFailureSummary.SUPPRESSED);
            }
            counter.addAndGet(failures.size());
            return result;
        }
    }

    // ================================================================== fixtures

    private static List<Map<String, Object>> errorBatch() {
        List<Map<String, Object>> items = new ArrayList<>();
        for (int i = 0; i < 10_000; i++) {
            int a = 1 + (i % 100);
            items.add(map(a == 100 ? author(BAD) : author(a)));
        }
        return items;
    }

    private static Metadata md(String token) {
        Metadata md = new Metadata();
        md.put(AUTH, "Bearer " + token);
        md.put(PRINCIPAL, token.startsWith("svc") ? "svc" : "anonymous");
        return md;
    }

    private static int num(String id) {
        Matcher m = AUTHOR_N.matcher(id);
        return m.matches() ? Integer.parseInt(m.group(1)) : 0;
    }

    private static DynamicMessage author(int n) {
        return author("author-" + n, "Author " + n);
    }

    private static DynamicMessage author(String id) {
        return author(id, "Bad " + id);
    }

    private static DynamicMessage author(String id, String name) {
        return DynamicMessage.newBuilder(AUTHOR)
                .setField(AUTHOR.findFieldByName("id"), id)
                .setField(AUTHOR.findFieldByName("name"), name)
                .setField(AUTHOR.findFieldByName("publisher_id"), publisherOf(id))
                .build();
    }

    /** author-n is published by pub-(n % 3) unless a test moved it. */
    static String publisherOf(String authorId) {
        return PUBLISHER_OF.getOrDefault(authorId, "pub-" + (num(authorId) % 3));
    }

    private static Map<String, Object> map(DynamicMessage message) {
        return ProtoJson.defaults().toMap(message);
    }

    private static FileDescriptor buildFile() {
        try {
            FieldOptions authorId = FieldOptions.newBuilder()
                    .setExtension(
                            GraphQlProto.field,
                            FieldRule.newBuilder()
                                    .setId(true)
                                    .setResolvesMany(ResolvesMany.newBuilder()
                                            .setType("Book")
                                            .setLoader("author_id"))
                                    .build())
                    .build();
            FieldOptions authorPublisher = FieldOptions.newBuilder()
                    .setExtension(
                            GraphQlProto.field,
                            FieldRule.newBuilder().addResolvesType("Publisher").build())
                    .build();
            FieldOptions bookAuthor = FieldOptions.newBuilder()
                    .setExtension(
                            GraphQlProto.field,
                            FieldRule.newBuilder().addResolvesType("Author").build())
                    .build();
            FileDescriptorProto proto = FileDescriptorProto.newBuilder()
                    .setName("enr/library.proto")
                    .setSyntax("proto3")
                    .setPackage("enr")
                    .addDependency("shiguchi/graphql.proto")
                    .addMessageType(DescriptorProto.newBuilder()
                            .setName("Author")
                            .addField(field("id", 1, FieldDescriptorProto.Type.TYPE_STRING, null)
                                    .setOptions(authorId))
                            .addField(field("name", 2, FieldDescriptorProto.Type.TYPE_STRING, null))
                            .addField(field("publisher_id", 3, FieldDescriptorProto.Type.TYPE_STRING, null)
                                    .setJsonName("publisherId")
                                    .setOptions(authorPublisher)))
                    .addMessageType(DescriptorProto.newBuilder()
                            .setName("Publisher")
                            .addField(field("id", 1, FieldDescriptorProto.Type.TYPE_STRING, null))
                            .addField(field("name", 2, FieldDescriptorProto.Type.TYPE_STRING, null)))
                    .addMessageType(DescriptorProto.newBuilder()
                            .setName("Publishers")
                            .addField(field("items", 1, FieldDescriptorProto.Type.TYPE_MESSAGE, ".enr.Publisher")
                                    .setLabel(FieldDescriptorProto.Label.LABEL_REPEATED)))
                    .addMessageType(DescriptorProto.newBuilder()
                            .setName("PublisherIds")
                            .addField(field("ids", 1, FieldDescriptorProto.Type.TYPE_STRING, null)
                                    .setLabel(FieldDescriptorProto.Label.LABEL_REPEATED)))
                    .addMessageType(DescriptorProto.newBuilder()
                            .setName("Book")
                            .addField(field("id", 1, FieldDescriptorProto.Type.TYPE_STRING, null))
                            .addField(field("author_id", 2, FieldDescriptorProto.Type.TYPE_STRING, null)
                                    .setJsonName("authorId")
                                    .setOptions(bookAuthor))
                            .addField(field("title", 3, FieldDescriptorProto.Type.TYPE_STRING, null)))
                    .addMessageType(DescriptorProto.newBuilder()
                            .setName("ListRequest")
                            .addField(field("count", 1, FieldDescriptorProto.Type.TYPE_INT32, null)))
                    .addMessageType(DescriptorProto.newBuilder()
                            .setName("Authors")
                            .addField(field("items", 1, FieldDescriptorProto.Type.TYPE_MESSAGE, ".enr.Author")
                                    .setLabel(FieldDescriptorProto.Label.LABEL_REPEATED)))
                    .addMessageType(DescriptorProto.newBuilder()
                            .setName("AuthorIds")
                            .addField(field("ids", 1, FieldDescriptorProto.Type.TYPE_STRING, null)
                                    .setLabel(FieldDescriptorProto.Label.LABEL_REPEATED)))
                    .addMessageType(DescriptorProto.newBuilder()
                            .setName("BooksRequest")
                            .addField(field("author_ids", 1, FieldDescriptorProto.Type.TYPE_STRING, null)
                                    .setJsonName("authorIds")
                                    .setLabel(FieldDescriptorProto.Label.LABEL_REPEATED)))
                    .addMessageType(DescriptorProto.newBuilder()
                            .setName("Books")
                            .addField(field("items", 1, FieldDescriptorProto.Type.TYPE_MESSAGE, ".enr.Book")
                                    .setLabel(FieldDescriptorProto.Label.LABEL_REPEATED)))
                    .addService(ServiceDescriptorProto.newBuilder()
                            .setName("Library")
                            .addMethod(method(
                                    "ListAuthors",
                                    "ListRequest",
                                    "Authors",
                                    GraphQlRule.newBuilder()
                                            .setName("authors")
                                            .setType(Op.QUERY)
                                            .build()))
                            .addMethod(method(
                                    "AuthorsByIds",
                                    "AuthorIds",
                                    "Authors",
                                    GraphQlRule.newBuilder()
                                            .setName("authorsByIds")
                                            .setType(Op.QUERY)
                                            .setLoaderFor("Author")
                                            .setLoaderIdsField("ids")
                                            .setLoaderResultField("items")
                                            .build()))
                            .addMethod(method(
                                    "PublishersByIds",
                                    "PublisherIds",
                                    "Publishers",
                                    GraphQlRule.newBuilder()
                                            .setName("publishersByIds")
                                            .setType(Op.QUERY)
                                            .setLoaderFor("Publisher")
                                            .setLoaderIdsField("ids")
                                            .setLoaderResultField("items")
                                            .build()))
                            .addMethod(method(
                                    "BooksByAuthors",
                                    "BooksRequest",
                                    "Books",
                                    GraphQlRule.newBuilder()
                                            .setName("booksByAuthors")
                                            .setType(Op.QUERY)
                                            .setLoaderFor("Book")
                                            .setLoaderIdsField("author_ids")
                                            .setLoaderResultField("items")
                                            .setGroupBy("author_id")
                                            .build())))
                    .build();
            return FileDescriptor.buildFrom(proto, new FileDescriptor[] {GraphQlProto.getDescriptor()});
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static MethodDescriptorProto.Builder method(String name, String in, String out, GraphQlRule rule) {
        return MethodDescriptorProto.newBuilder()
                .setName(name)
                .setInputType(".enr." + in)
                .setOutputType(".enr." + out)
                .setOptions(MethodOptions.newBuilder().setExtension(GraphQlProto.graphql, rule));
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

    private static Path writeDescriptorSet() throws Exception {
        Path path = Files.createTempFile("enr-library", ".pb");
        FileDescriptorSet set = FileDescriptorSet.newBuilder()
                .addFile(DescriptorProtos.getDescriptor().toProto())
                .addFile(GraphQlProto.getDescriptor().toProto())
                .addFile(FILE.toProto())
                .build();
        Files.write(path, set.toByteArray());
        return path;
    }

    private static final Pattern AUTHOR_N = Pattern.compile("author-(\\d+)");

    private static io.grpc.MethodDescriptor<DynamicMessage, DynamicMessage> unary(
            String name, Descriptor in, Descriptor out) {
        return io.grpc.MethodDescriptor.<DynamicMessage, DynamicMessage>newBuilder()
                .setType(MethodType.UNARY)
                .setFullMethodName("enr.Library/" + name)
                .setRequestMarshaller(DynamicMessageMarshaller.forDescriptor(in))
                .setResponseMarshaller(DynamicMessageMarshaller.forDescriptor(out))
                .build();
    }

    private static Server startBackend() throws Exception {
        ServerServiceDefinition service = ServerServiceDefinition.builder("enr.Library")
                .addMethod(
                        unary("ListAuthors", LIST_REQUEST, AUTHORS), ServerCalls.asyncUnaryCall((request, observer) -> {
                            observer.onNext(DynamicMessage.newBuilder(AUTHORS).build());
                            observer.onCompleted();
                        }))
                .addMethod(
                        unary("AuthorsByIds", AUTHOR_IDS, AUTHORS), ServerCalls.asyncUnaryCall((request, observer) -> {
                            @SuppressWarnings("unchecked")
                            List<String> ids = (List<String>) request.getField(AUTHOR_IDS.findFieldByName("ids"));
                            AUTHOR_CALLS.add(List.copyOf(ids));
                            DynamicMessage.Builder reply = DynamicMessage.newBuilder(AUTHORS);
                            for (String id : ids)
                                reply.addRepeatedField(
                                        AUTHORS.findFieldByName("items"), author(id, "Author " + num(id)));
                            observer.onNext(reply.build());
                            observer.onCompleted();
                        }))
                .addMethod(
                        unary("PublishersByIds", PUBLISHER_IDS, PUBLISHERS),
                        ServerCalls.asyncUnaryCall((request, observer) -> {
                            @SuppressWarnings("unchecked")
                            List<String> ids = (List<String>) request.getField(PUBLISHER_IDS.findFieldByName("ids"));
                            PUBLISHER_CALLS.add(List.copyOf(ids));
                            DynamicMessage.Builder reply = DynamicMessage.newBuilder(PUBLISHERS);
                            for (String id : ids) {
                                reply.addRepeatedField(
                                        PUBLISHERS.findFieldByName("items"),
                                        DynamicMessage.newBuilder(PUBLISHER)
                                                .setField(PUBLISHER.findFieldByName("id"), id)
                                                .setField(
                                                        PUBLISHER.findFieldByName("name"),
                                                        PUBLISHER_NAME.getOrDefault(id, "Publisher " + id))
                                                .build());
                            }
                            observer.onNext(reply.build());
                            observer.onCompleted();
                        }))
                .addMethod(
                        unary("BooksByAuthors", BOOKS_REQUEST, BOOKS),
                        ServerCalls.asyncUnaryCall((request, observer) -> {
                            @SuppressWarnings("unchecked")
                            List<String> ids =
                                    (List<String>) request.getField(BOOKS_REQUEST.findFieldByName("author_ids"));
                            BOOK_CALLS.add(List.copyOf(ids));
                            if (ids.contains(BAD)) {
                                observer.onError(Status.UNAVAILABLE
                                        .withDescription("backend down for " + BAD)
                                        .asRuntimeException());
                                return;
                            }
                            DynamicMessage.Builder reply = DynamicMessage.newBuilder(BOOKS);
                            for (String id : ids) {
                                int n = num(id);
                                for (int k = 1; k <= n % 4; k++) {
                                    reply.addRepeatedField(
                                            BOOKS.findFieldByName("items"),
                                            DynamicMessage.newBuilder(BOOK)
                                                    .setField(BOOK.findFieldByName("id"), "book-" + n + "-" + k)
                                                    .setField(BOOK.findFieldByName("author_id"), id)
                                                    .setField(BOOK.findFieldByName("title"), "Book " + n + "-" + k)
                                                    .build());
                                }
                            }
                            observer.onNext(reply.build());
                            observer.onCompleted();
                        }))
                .build();
        ServerInterceptor capture = new ServerInterceptor() {
            @Override
            public <Q, R> ServerCall.Listener<Q> interceptCall(
                    ServerCall<Q, R> call, Metadata headers, ServerCallHandler<Q, R> next) {
                if (call.getMethodDescriptor().getFullMethodName().endsWith("BooksByAuthors")) {
                    Map<String, String> h = new HashMap<>();
                    if (headers.get(AUTH) != null) h.put("authorization", headers.get(AUTH));
                    if (headers.get(PRINCIPAL) != null) h.put("x-principal", headers.get(PRINCIPAL));
                    BOOK_HEADERS.add(h);
                }
                return next.startCall(call, headers);
            }
        };
        return ServerBuilder.forPort(0)
                .addService(ServerInterceptors.intercept(service, capture))
                .build()
                .start();
    }
}
