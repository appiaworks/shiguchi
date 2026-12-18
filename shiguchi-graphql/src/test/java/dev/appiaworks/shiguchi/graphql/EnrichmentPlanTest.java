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
import java.util.stream.Collectors;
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
    /** AuthorsByIds leaves this id out of its reply (not found). */
    private static final String MISSING_AUTHOR = "author-404";
    /** AuthorsByIds fails any call carrying this id. */
    private static final String FAILING_AUTHOR = "author-500";
    /** Name of each author id, as AuthorsByIds returns it; a test may rename one. */
    private static final Map<String, String> AUTHOR_NAME = new java.util.concurrent.ConcurrentHashMap<>();

    private static Server backend;
    private static Path pbFile;
    private static Baseline gql; // max-batch-size 0, no error cap (like PlainEngine)
    private static Baseline gqlCapped50; // max-batch-size 50 + the production per-request error cap
    private static Baseline gqlCached; // cache.Author + cache.Publisher, built on first use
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
        for (Baseline b : new Baseline[] {gql, gqlCapped50, gqlCached}) if (b != null) b.channel.shutdownNow();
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
        AUTHOR_NAME.clear();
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
                .select("id", "name")
                .join("books", b -> b.select("id", "title"))
                .build();
        EnrichResult viaPlan = executor.enrich(plan, items, md("t")).block();
        List<Map<String, Object>> viaGql = gql.data("{ enrichAuthors { id name books { id title } } }", items, "t");
        assertThat(viaPlan.failures()).isEmpty();
        assertThat(viaPlan.items()).isEqualTo(viaGql);
        assertThat(viaPlan.items().toString()).isEqualTo(viaGql.toString()); // key order too

        // second level: Book.author resolved by id (resolves_type Author, loader_for Author)
        EnrichmentPlan nested = EnrichmentPlan.of(AUTHOR)
                .select("id")
                .join("books", b -> b.select("id", "title").join("author", a -> a.select("name")))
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
                                .select("id")
                                .join("books", b -> b.select("id"))
                                .build(),
                        items,
                        md("t"))
                .block();
        assertThat(BOOK_CALLS).hasSize(1);
        assertThat(BOOK_CALLS.get(0)).containsExactly("author-1", "author-2", "author-3", "author-4", "author-5");

        BOOK_CALLS.clear();
        executor.enrich(
                        EnrichmentPlan.of(AUTHOR)
                                .select("id")
                                .join("books", b -> b.select("id"))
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
                .select("id", "name")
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
                                .select("id")
                                .join("books", b -> b.select("id"))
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
                                .select("id")
                                .join("books", b -> b.select("id").joinWith("x", failing3, "authorId"))
                                .build(),
                        deep,
                        md("t"))
                .block();
        assertThat(d.failures().keySet()).containsExactly(0, 2);
        assertThat(d.failures().get(0)).hasSize(1);
        assertThat(d.failures().get(2)).hasSize(1);
        assertThat(d.failures().get(0).get(0).path()).isEqualTo("Author.books.x");

        // (c) whole-chunk failure, 10 000 items/100 distinct, chunk 50: plan vs GraphQL (production cap copy)
        EnrichResult c = executor.enrich(
                        EnrichmentPlan.of(AUTHOR)
                                .select("id", "name")
                                .join("books", b -> b.select("id", "title"))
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
                                .select("id")
                                .join("books", b -> b.select("id"))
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
                                .select("id")
                                .join("books", b -> b.select("id"))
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
        assertThatThrownBy(() -> EnrichmentPlan.of(AUTHOR).select("nmae").build())
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("nmae");
        assertThatThrownBy(() -> EnrichmentPlan.of(AUTHOR)
                        .join("bookz", b -> b.select("id"))
                        .build())
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("books");
        assertThatThrownBy(() -> EnrichmentPlan.of(AUTHOR)
                        .join("books", b -> b.select("titel"))
                        .build())
                .hasMessageContaining("Book.titel");
        assertThatThrownBy(() -> EnrichmentPlan.of(AUTHOR)
                        .joinWith("x", (k, m) -> Mono.just(Map.of()), "nope")
                        .build())
                .hasMessageContaining("nope");
        // proto spelling is accepted and normalised
        EnrichmentPlan p = EnrichmentPlan.of(AUTHOR)
                .join("books", b -> b.select("author_id"))
                .build();
        assertThat(p.joins().get(0).child().includes()).containsExactly("authorId");
    }

    @Test
    @Order(6)
    @DisplayName("GIVEN a service token WHEN enriched by plan SHOULD reach the backend as metadata")
    void given_token_when_enriched_should_forwardMetadata() {
        executor.enrich(
                        EnrichmentPlan.of(AUTHOR)
                                .select("id")
                                .join("books", b -> b.select("id"))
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
                .select("id", "name")
                .join("books", b -> b.select("id", "title").join("author", a -> a.select("name")))
                .build();
        assertThat(fromSel.toString()).isEqualTo(built.toString());
        List<Map<String, Object>> items = List.of(map(author(1)), map(author(3)), map(author(7)));
        assertThat(executor.enrich(fromSel, items, md("t")).block().items())
                .isEqualTo(gql.data("{ enrichAuthors { id name books { id title author { name } } } }", items, "t"));
    }

    // ================================================================== protobuf Message items

    private static EnrichmentPlan bookWithAuthor() {
        return EnrichmentPlan.of(BOOK)
                .select("id", "title")
                .join("author", a -> a.select("id", "name"))
                .build();
    }

    private static DynamicMessage bookMessage(String id, String authorId) {
        DynamicMessage.Builder b = DynamicMessage.newBuilder(BOOK)
                .setField(BOOK.findFieldByName("id"), id)
                .setField(BOOK.findFieldByName("title"), "Title " + id);
        if (authorId != null) b.setField(BOOK.findFieldByName("author_id"), authorId);
        return b.build();
    }

    @Test
    @Order(9)
    @DisplayName("GIVEN Book messages WHEN enriched SHOULD give the same items as the same Books passed as maps")
    void given_bookMessages_when_enriched_should_matchMapPath() {
        List<DynamicMessage> messages =
                List.of(bookMessage("b1", "author-1"), bookMessage("b2", "author-3"), bookMessage("b3", "author-1"));
        List<Map<String, Object>> maps =
                messages.stream().map(EnrichmentPlanTest::map).toList();

        EnrichResult viaMaps = executor.enrich(bookWithAuthor(), maps, md("t")).block();
        AUTHOR_CALLS.clear();
        EnrichResult viaMessages =
                executor.enrich(bookWithAuthor(), messages, md("t")).block();

        assertThat(viaMessages.items()).isEqualTo(viaMaps.items());
        assertThat(viaMessages.failures()).isEmpty();
        assertThat(AUTHOR_CALLS).hasSize(1);
        assertThat(AUTHOR_CALLS.get(0)).containsExactlyInAnyOrder("author-1", "author-3");
        assertThat(viaMessages.items().get(0).get("author")).isEqualTo(Map.of("id", "author-1", "name", "Author 1"));
    }

    @Test
    @Order(10)
    @DisplayName("GIVEN a batch mixing a Book message and a Book map WHEN enriched SHOULD enrich both in one load")
    void given_mixedMessageAndMap_when_enriched_should_enrichBoth() {
        List<Object> batch = List.of(bookMessage("b1", "author-1"), book("b2", "author-2"));

        EnrichResult r = executor.enrich(bookWithAuthor(), batch, md("t")).block();

        assertThat(r.failures()).isEmpty();
        assertThat(AUTHOR_CALLS).hasSize(1);
        assertThat(AUTHOR_CALLS.get(0)).containsExactlyInAnyOrder("author-1", "author-2");
        assertThat(r.items().get(0))
                .containsEntry("id", "b1")
                .containsEntry("author", Map.of("id", "author-1", "name", "Author 1"));
        assertThat(r.items().get(1))
                .containsEntry("id", "b2")
                .containsEntry("author", Map.of("id", "author-2", "name", "Author 2"));
    }

    @Test
    @Order(11)
    @DisplayName("GIVEN an Author message in a Book plan WHEN the enrich is subscribed SHOULD fail with"
            + " IllegalArgumentException naming both types")
    void given_messageOfWrongType_when_subscribed_should_throwIllegalArgument() {
        reactor.core.publisher.Mono<EnrichResult> mono = executor.enrich(bookWithAuthor(), List.of(author(1)), md("t"));

        assertThatThrownBy(mono::block)
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining(AUTHOR.getFullName())
                .hasMessageContaining(BOOK.getFullName());
        assertThat(AUTHOR_CALLS).isEmpty();
    }

    @Test
    @Order(12)
    @DisplayName("GIVEN an item that is neither a Message nor a Map WHEN the enrich is subscribed SHOULD fail with"
            + " IllegalArgumentException")
    void given_itemNeitherMessageNorMap_when_subscribed_should_throwIllegalArgument() {
        reactor.core.publisher.Mono<EnrichResult> mono =
                executor.enrich(bookWithAuthor(), List.of(book("b1", "author-1"), "b2"), md("t"));

        assertThatThrownBy(mono::block)
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("neither a protobuf Message nor a Map");
        assertThat(AUTHOR_CALLS).isEmpty();
    }

    @Test
    @Order(13)
    @DisplayName("GIVEN a Book message with author_id unset WHEN enriched SHOULD not send an empty key to the loader"
            + " and resolve its author to null")
    void given_messageWithUnsetKey_when_enriched_should_resolveNull() {
        List<DynamicMessage> batch = List.of(bookMessage("b1", null), bookMessage("b2", "author-2"));

        EnrichResult r = executor.enrich(bookWithAuthor(), batch, md("t")).block();

        assertThat(r.failures()).isEmpty();
        assertThat(AUTHOR_CALLS).hasSize(1);
        assertThat(AUTHOR_CALLS.get(0)).containsExactly("author-2");
        assertThat(r.items().get(0)).containsEntry("id", "b1");
        assertThat(r.items().get(0).get("author")).isNull();
        assertThat(r.items().get(1).get("author")).isEqualTo(Map.of("id", "author-2", "name", "Author 2"));
    }

    // ================================================================== caches and dependencies

    /** Author and Publisher cached; one pipeline shared by GraphQL and the plan executor. */
    private static Baseline cachedBaseline() {
        if (gqlCached == null) {
            try {
                gqlCached = Baseline.build(pbFile, backend.getPort(), 0, false, c -> {
                    for (String type : List.of("Author", "Publisher")) {
                        DataLoaderConfig.TypeCache tc = new DataLoaderConfig.TypeCache();
                        tc.setTtl(java.time.Duration.ofMinutes(10));
                        tc.setMaxSize(10_000);
                        c.getCache().put(type, tc);
                    }
                });
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        }
        gqlCached.caches.evictAll("Author");
        gqlCached.caches.evictAll("Publisher");
        return gqlCached;
    }

    private static final String THREE_LEVELS =
            "{ enrichAuthors { id books { id author { name publisher { name } } } } }";

    private static EnrichmentPlan threeLevels() {
        return EnrichmentPlan.of(AUTHOR)
                .select("id")
                .join(
                        "books",
                        b -> b.select("id")
                                .join("author", a -> a.select("name").join("publisher", p -> p.select("name"))))
                .build();
    }

    private static List<Map<String, Object>> authors(int from, int to) {
        List<Map<String, Object>> items = new ArrayList<>();
        for (int n = from; n <= to; n++) items.add(map(author(n)));
        return items;
    }

    private static Map<String, Object> book(String id, String authorId) {
        Map<String, Object> book = new LinkedHashMap<>();
        book.put("id", id);
        book.put("authorId", authorId);
        book.put("title", "Title " + id);
        return book;
    }

    @Test
    @Order(20)
    @DisplayName("GIVEN cache.Author and cache.Publisher WHEN the same batch is enriched twice SHOULD make 0 calls"
            + " for them the second time, and fetch only the misses of a wider batch")
    void given_cachedTypes_when_enrichedTwice_should_makeZeroCalls() {
        Baseline cached = cachedBaseline();
        EnrichmentExecutor exec = new EnrichmentExecutor(cached.loaders);
        List<Map<String, Object>> items = authors(1, 12);

        EnrichResult first = exec.enrich(threeLevels(), items, md("t")).block();
        assertThat(AUTHOR_CALLS).hasSize(1);
        assertThat(PUBLISHER_CALLS).hasSize(1);
        assertThat(first.items()).isEqualTo(gql.data(THREE_LEVELS, items, "t"));

        BOOK_CALLS.clear();
        AUTHOR_CALLS.clear();
        PUBLISHER_CALLS.clear();
        EnrichResult second = exec.enrich(threeLevels(), items, md("t")).block();
        assertThat(AUTHOR_CALLS).isEmpty();
        assertThat(PUBLISHER_CALLS).isEmpty();
        assertThat(BOOK_CALLS).hasSize(1); // grouped (one-to-many) loads are never cached
        assertThat(second.items()).isEqualTo(first.items());

        // 13..15 are new (all have books); their publishers pub-1, pub-2, pub-0 are cached
        AUTHOR_CALLS.clear();
        exec.enrich(threeLevels(), authors(1, 15), md("t")).block();
        assertThat(AUTHOR_CALLS).hasSize(1);
        assertThat(AUTHOR_CALLS.get(0)).containsExactlyInAnyOrder("author-13", "author-14", "author-15");
        assertThat(PUBLISHER_CALLS).isEmpty();
    }

    @Test
    @Order(21)
    @DisplayName("GIVEN a not-found and a failing key WHEN enriched twice over a cache SHOULD ask for both again")
    void given_failedAndMissingKeys_when_enrichedTwice_should_notCacheThem() {
        EnrichmentExecutor exec = new EnrichmentExecutor(cachedBaseline().loaders);
        List<Map<String, Object>> books =
                List.of(book("b1", "author-1"), book("b2", MISSING_AUTHOR), book("b3", FAILING_AUTHOR));
        EnrichmentPlan plan = EnrichmentPlan.of(BOOK)
                .select("id")
                .join("author", a -> a.select("name"))
                .maxBatch(1) // isolate the failing key in its own call
                .build();

        EnrichResult first = exec.enrich(plan, books, md("t")).block();
        assertThat(first.failures().keySet()).containsExactly(2);
        assertThat(first.items().get(1).get("author")).isNull();
        assertThat(AUTHOR_CALLS).hasSize(3);

        AUTHOR_CALLS.clear();
        EnrichResult second = exec.enrich(plan, books, md("t")).block();
        assertThat(AUTHOR_CALLS).containsExactlyInAnyOrder(List.of(MISSING_AUTHOR), List.of(FAILING_AUTHOR));
        assertThat(second.failures().keySet()).containsExactly(2);
        assertThat(second.items().get(0).get("author")).isEqualTo(Map.of("name", "Author 1"));
    }

    @Test
    @Order(22)
    @DisplayName("GIVEN a GraphQL query warmed the cache WHEN the same data is enriched by plan SHOULD make 0 calls")
    void given_graphQlWarmedCache_when_enrichedByPlan_should_makeZeroCalls() {
        Baseline cached = cachedBaseline();
        List<Map<String, Object>> items = authors(1, 12);
        List<Map<String, Object>> viaGql = cached.data(THREE_LEVELS, items, "t");
        assertThat(AUTHOR_CALLS).isNotEmpty();
        assertThat(PUBLISHER_CALLS).isNotEmpty();

        AUTHOR_CALLS.clear();
        PUBLISHER_CALLS.clear();
        EnrichResult viaPlan = new EnrichmentExecutor(cached.loaders)
                .enrich(threeLevels(), items, md("t"))
                .block();
        assertThat(AUTHOR_CALLS).isEmpty();
        assertThat(PUBLISHER_CALLS).isEmpty();
        assertThat(viaPlan.items()).isEqualTo(viaGql);
    }

    @Test
    @Order(23)
    @DisplayName(
            "GIVEN DataLoaderCaches.put WHEN enriched SHOULD use the put entity with 0 calls; after evict SHOULD refetch")
    void given_putEntity_when_enriched_should_useItUntilEvicted() {
        Baseline cached = cachedBaseline();
        EnrichmentExecutor exec = new EnrichmentExecutor(cached.loaders);
        EnrichmentPlan plan = EnrichmentPlan.of(BOOK)
                .select("id")
                .join("author", a -> a.select("name"))
                .build();
        List<Map<String, Object>> books = List.of(book("b1", "author-1"), book("b2", "author-2"));

        assertThat(cached.caches.put("Author", "author-1", map(author("author-1", "Pushed"))))
                .isTrue();
        assertThat(cached.caches.put("Author", "author-2", author("author-2", "From message")))
                .isTrue();
        EnrichResult r = exec.enrich(plan, books, md("t")).block();
        assertThat(AUTHOR_CALLS).isEmpty();
        assertThat(r.items().get(0).get("author")).isEqualTo(Map.of("name", "Pushed"));
        assertThat(r.items().get(1).get("author")).isEqualTo(Map.of("name", "From message"));

        assertThat(cached.caches.evict("Author", "author-1")).isTrue();
        EnrichResult after = exec.enrich(plan, books, md("t")).block();
        assertThat(AUTHOR_CALLS).containsExactly(List.of("author-1"));
        assertThat(after.items().get(0).get("author")).isEqualTo(Map.of("name", "Author 1"));
    }

    @Test
    @Order(24)
    @DisplayName(
            "GIVEN trackDependencies WHEN Book -> Author -> Publisher is enriched SHOULD list every entity per item,"
                    + " shared, missing and failed keys included")
    void given_trackDependencies_when_enriched_should_listDependencies() {
        List<Map<String, Object>> books = List.of(
                book("b1", "author-1"),
                book("b2", "author-1"), // shares author-1
                book("b3", "author-2"),
                book("b4", MISSING_AUTHOR),
                book("b5", FAILING_AUTHOR));
        EnrichmentPlan.Builder builder = EnrichmentPlan.of(BOOK)
                .select("id")
                .join("author", a -> a.select("name").join("publisher", p -> p.select("name")))
                .maxBatch(1);
        EnrichResult untracked =
                executor.enrich(builder.build(), books, md("t")).block();
        assertThat(untracked.dependencies()).isEmpty();

        EnrichResult r = executor.enrich(builder.trackDependencies().build(), books, md("t"))
                .block();
        Set<EntityRef> one = Set.of(EntityRef.entity("Author", "author-1"), EntityRef.entity("Publisher", "pub-1"));
        assertThat(r.dependencies().get(0)).isEqualTo(one);
        assertThat(r.dependencies().get(1)).isEqualTo(one);
        assertThat(r.dependencies().get(2))
                .isEqualTo(Set.of(EntityRef.entity("Author", "author-2"), EntityRef.entity("Publisher", "pub-2")));
        assertThat(r.dependencies().get(3)).isEqualTo(Set.of(EntityRef.entity("Author", MISSING_AUTHOR)));
        assertThat(r.dependencies().get(4)).isEqualTo(Set.of(EntityRef.entity("Author", FAILING_AUTHOR)));
        assertThat(r.failures().keySet()).containsExactly(4);
        assertThat(r.dependencies().keySet()).containsExactly(0, 1, 2, 3, 4);
        assertThat(EnrichmentPlan.of(BOOK)
                        .select("id")
                        .build()
                        .withDependencies()
                        .tracksDependencies())
                .isTrue();

        // one-to-many: the group (loader name + parent key) and every child loaded
        EnrichResult g = executor.enrich(
                        EnrichmentPlan.of(AUTHOR)
                                .select("id")
                                .join("books", b -> b.select("id"))
                                .trackDependencies()
                                .build(),
                        List.of(map(author(1)), map(author(3))),
                        md("t"))
                .block();
        assertThat(g.dependencies().get(1))
                .contains(
                        EntityRef.entity("Book", "book-3-1"),
                        EntityRef.entity("Book", "book-3-2"),
                        EntityRef.entity("Book", "book-3-3"))
                .anySatisfy(ref -> {
                    assertThat(ref.kind()).isEqualTo(EntityRef.Kind.GROUP);
                    assertThat(ref.name()).startsWith("Book#");
                    assertThat(ref.id()).isEqualTo("author-3");
                })
                .hasSize(4);
    }

    @Test
    @Order(25)
    @DisplayName("GIVEN Publisher joined at two levels WHEN enriched SHOULD match GraphQL; with a cache SHOULD load"
            + " each publisher once")
    void given_sameTypeAtTwoLevels_when_enriched_should_matchGraphQl() {
        EnrichmentPlan plan = EnrichmentPlan.of(AUTHOR)
                .select("id")
                .join("publisher", p -> p.select("name"))
                .join(
                        "books",
                        b -> b.select("id")
                                .join("author", a -> a.select("id").join("publisher", p -> p.select("name"))))
                .build();
        String query = "{ enrichAuthors { id publisher { name } books { id author { id publisher { name } } } } }";
        List<Map<String, Object>> items = authors(1, 9);

        EnrichResult r = executor.enrich(plan, items, md("t")).block();
        assertThat(PUBLISHER_CALLS).hasSize(2); // one batched call per level
        assertThat(r.failures()).isEmpty();
        List<Map<String, Object>> viaGql = gql.data(query, items, "t");
        assertThat(r.items()).isEqualTo(viaGql);
        assertThat(r.items().toString()).isEqualTo(viaGql.toString());

        PUBLISHER_CALLS.clear();
        EnrichResult c = new EnrichmentExecutor(cachedBaseline().loaders)
                .enrich(plan, items, md("t"))
                .block();
        assertThat(PUBLISHER_CALLS).hasSize(1); // the second level hits what the first cached
        assertThat(c.items()).isEqualTo(r.items());
    }

    @Test
    @Order(26)
    @DisplayName("GIVEN a joinWith on a repeated key field set to FAIL on missing keys WHEN an item has no ids SHOULD"
            + " join an empty list, not fail")
    void given_idListJoinWithFail_when_itemHasNoIds_should_joinEmptyList() {
        List<List<String>> calls = new CopyOnWriteArrayList<>();
        BatchLoader authors = (keys, md) -> {
            calls.add(List.copyOf(keys));
            Map<String, Map<String, Object>> found = new LinkedHashMap<>();
            for (String k : keys) found.put(k, Map.of("id", k));
            return Mono.just(found);
        };
        EnrichmentPlan plan = EnrichmentPlan.of(AUTHOR_IDS)
                .joinWith("authors", authors, "ids")
                .onMissingKey(EnrichmentPlan.MissingKey.FAIL)
                .build();

        EnrichResult r = executor.enrich(plan, List.of(Map.of(), Map.of("ids", List.of("a1"))), md("t"))
                .block();

        assertThat(r.failures()).isEmpty();
        assertThat(r.items().get(0).get("authors")).isEqualTo(List.of());
        assertThat(r.items().get(1).get("authors")).isEqualTo(List.of(Map.of("id", "a1")));
        assertThat(calls).containsExactly(List.of("a1"));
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

        /** Set by {@link #build(Path, int, int, boolean, java.util.function.Consumer)}: the pipeline's caches. */
        DataLoaderCaches caches;

        static Baseline build(Path pb, int port, int maxBatchSize, boolean cap) throws Exception {
            return build(pb, port, maxBatchSize, cap, c -> {});
        }

        static Baseline build(
                Path pb, int port, int maxBatchSize, boolean cap, java.util.function.Consumer<DataLoaderConfig> custom)
                throws Exception {
            GatewayProperties props = new GatewayProperties();
            props.getGraphql().getDataLoader().setMaxBatchSize(maxBatchSize);
            custom.accept(props.getGraphql().getDataLoader());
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
            DataLoaderCaches caches = new DataLoaderCaches(dlConfig);
            BatchLoaderPipeline pipeline = new BatchLoaderPipeline(grpcLoaders, null, dlConfig, List.of(), caches);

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
            Baseline baseline = new Baseline(
                    GraphQL.newGraphQL(schema).build(),
                    pipeline,
                    new GrpcMetadataPopulator(props),
                    channel,
                    EnrichmentExecutor.Loaders.of(pipeline),
                    cap);
            baseline.caches = caches;
            return baseline;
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
                            if (ids.contains(FAILING_AUTHOR)) {
                                observer.onError(Status.UNAVAILABLE
                                        .withDescription("authors down for " + FAILING_AUTHOR)
                                        .asRuntimeException());
                                return;
                            }
                            DynamicMessage.Builder reply = DynamicMessage.newBuilder(AUTHORS);
                            for (String id : ids) {
                                if (id.equals(MISSING_AUTHOR)) continue; // not found: left out of the reply
                                reply.addRepeatedField(
                                        AUTHORS.findFieldByName("items"),
                                        author(id, AUTHOR_NAME.getOrDefault(id, "Author " + num(id))));
                            }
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

    @Test
    @Order(90)
    @DisplayName("GIVEN mutable caller and loader data WHEN enriched SHOULD return a result that is immutable at every"
            + " depth, detached from that data, with shared values as one instance")
    void given_mutableSources_when_enriched_should_returnDetachedImmutableResult() {
        List<Object> loaderTags = new ArrayList<>(List.of("a"));
        Map<String, Object> loaderNested = new LinkedHashMap<>(Map.of("tags", loaderTags));
        BatchLoader extra = (keys, md) ->
                Mono.just(keys.stream().collect(Collectors.toMap(k -> k, k -> Map.of("nested", loaderNested))));
        Map<String, Object> callerNested = new LinkedHashMap<>(Map.of("city", "Lima"));
        Map<String, Object> item = map(author(1));
        item.put("address", callerNested);
        EnrichmentPlan plan = EnrichmentPlan.of(AUTHOR)
                .selectAll()
                .joinWith("extra", extra, "id")
                .join("books", b -> b.select("id"))
                .build();

        EnrichResult r = executor.enrich(plan, List.of(item, item), md("t")).block();
        String before = r.items().toString();
        loaderTags.add("b");
        loaderNested.put("x", 1);
        callerNested.put("city", "Quito");

        assertThat(r.items().toString()).isEqualTo(before);
        assertImmutable(r.items());
        assertThat(r.items().get(0).get("extra")).isSameAs(r.items().get(1).get("extra"));
        assertThat((List<?>) r.items().get(0).get("books")).isNotEmpty();
    }

    private static void assertImmutable(Object v) {
        if (v instanceof Map<?, ?> m) {
            @SuppressWarnings("unchecked")
            Map<Object, Object> raw = (Map<Object, Object>) m;
            assertThatThrownBy(() -> raw.put("zz", 1)).isInstanceOf(UnsupportedOperationException.class);
            if (!raw.isEmpty()) {
                Map.Entry<Object, Object> first = raw.entrySet().iterator().next();
                assertThatThrownBy(() -> first.setValue(null)).isInstanceOf(UnsupportedOperationException.class);
            }
            m.values().forEach(EnrichmentPlanTest::assertImmutable);
        } else if (v instanceof List<?> l) {
            @SuppressWarnings("unchecked")
            List<Object> raw = (List<Object>) l;
            assertThatThrownBy(() -> raw.add(1)).isInstanceOf(UnsupportedOperationException.class);
            l.forEach(EnrichmentPlanTest::assertImmutable);
        }
    }
}
