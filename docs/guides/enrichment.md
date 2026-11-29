# Enrichment without a query

!!! note "Experimental"
    `Enricher`, `EnrichmentPlan`, `EnrichResult`, `EntityRef` and `DataLoaderCaches` are
    `@ApiStatus(EXPERIMENTAL)`: they may change in a minor release.

A Kafka consumer, a batch job or a stream operator often holds records that point at other entities by
id (an order with a `customer_id`) and needs them joined before it writes the result somewhere: a
search index, a warehouse table, another topic. The GraphQL schema already knows how to load those
entities in batches. The `Enricher` uses that knowledge directly. You hand it a batch of messages and
an `EnrichmentPlan` saying what to join, and it loads every relationship once per level for the whole
batch, through the same loaders, chunking and per-type cache as GraphQL requests, with no query parsed
or executed.

- N records over K distinct customers cost **one** backend call with K ids (per `max-batch-size` chunk).
- With `data-loader.cache.Customer` set, the next batch costs **no** call for customers already loaded,
  and GraphQL requests share those cached entities.
- A failed load fails only the records that needed it, reported by index.

The `Enricher` bean is there whenever GraphQL is on (`shiguchi.graphql.enabled`, the default). It
works in an application with no web server; see [A headless application](#a-headless-application).

## A plan

```java
@Autowired Enricher enricher;

EnrichmentPlan plan = enricher.plan("ShopOrder")      // the message type, as named in the schema
        .select("id", "name")                       // fields to keep (JSON or proto names)
        .join("customer", c -> c                     // a relationship field, as GraphQL names it
                .select("id", "name", "tier")
                .join("region", r -> r.select("name")))
        .onMissingKey(EnrichmentPlan.MissingKey.SKIP) // the default
        .maxBatch(200)                               // at most 200 ids per call for this plan
        .build();
```

- `join` names a relationship field exactly as the GraphQL schema has it: from `resolves_type`
  (`customer_id` gives `customer`), `resolves_many` (`books`), a YAML `relationships` entry or a
  `RelationshipDefinition` bean. See [How the pieces combine](graphql-annotations.md#how-the-pieces-combine).
- `plan` takes the type as the schema names it, by its proto full name, or by a simple name only one
  type carries, the spellings configuration keys accept (`rel.Order` and `ShopOrder` are the same
  plan when the service has `graphql-type-prefix: Shop`). The same goes for `changes`, `versionField`,
  `loader` and `DataLoaderCaches`; dependencies and `EntityRef`s always report the GraphQL name.
- Without `select`, every field of the type is kept; `selectAll()` says so explicitly next to joins.
- `build()` checks every field and relationship against the descriptors and throws
  `IllegalArgumentException` listing the known names when one does not exist, so a typo fails at
  startup, not on the first batch.
- A plan is immutable and thread-safe: build it once and use it for every batch. It is fixed when it
  is built: a schema reload or a new relationship does not change a plan you already hold, so build a
  new one to pick them up.
- `maxBatch(n)` narrows `shiguchi.graphql.data-loader.max-batch-size` for this plan's calls; it never
  widens it.
- `onMissingKey(FAIL)` reports a record whose join key is unset (absent, null, or a blank string) as a
  failure; `SKIP` (the default) leaves the join `null` (`[]` for a list) with no backend call.

### A loader of your own

`joinWith` joins from a `BatchLoader` you write, keyed by a field of the type. It is batched and
chunked like a relationship, but not cached:

```java
BatchLoader stock = (skus, metadata) -> inventoryClient.levels(skus); // Mono<Map<sku, Map<String, Object>>>

EnrichmentPlan plan = enricher.plan("ShopItem")
        .select("sku", "qty")
        .joinWith("stock", stock, "sku", s -> s.select("available"))
        .build();
```

## From a GraphQL selection

The same plan, written as the selection set of a query. It is parsed, never executed; fields without
a selection are kept, fields with one are joined. Arguments, fragments and directives are rejected.

```java
EnrichmentPlan plan = enricher.fromSelection("ShopOrder",
        "{ id name customer { id name tier region { name } } }");
```

Use it to keep the shape in configuration, or to reuse a selection a GraphQL client already sends.
`plan.withDependencies()` turns on [dependency tracking](#keeping-enriched-data-fresh) for it.

## Enriching a batch

Items are protobuf messages of the plan's type or JSON-shaped maps (field names as the JSON mapping
writes them, `customerId`), which is what a JSON Kafka value deserializes to. A message can be the
generated class (`ShopOrder.parseFrom(bytes)`) or a `DynamicMessage`; its type must be the plan's
root type, or the returned `Mono` fails with an `IllegalArgumentException` naming both types. One
batch may mix messages and maps. An unset id field (proto3 reads it as `""`) loads nothing and leaves
the join null. Whatever the input, `result.items()` holds JSON-shaped maps:

```java
Mono<EnrichResult> result = enricher.enrich(plan, records);            // no metadata
Mono<EnrichResult> result = enricher.enrich(plan, records, metadata);  // io.grpc.Metadata
```

Input (three records, two customers):

```json
[
  { "id": "order-1", "name": "Desk",  "customerId": "cust-2" },
  { "id": "order-2", "name": "Chair", "customerId": "cust-3" },
  { "id": "order-3", "name": "Lamp",  "customerId": "cust-2" }
]
```

One `GetCustomers` call with `cust-2, cust-3`, one `GetRegions` call with their regions, and
`result.items()`:

```json
[
  { "id": "order-1", "name": "Desk",
    "customer": { "id": "cust-2", "name": "Customer cust-2", "tier": "silver",
                  "region": { "name": "Region region-3" } } },
  { "id": "order-2", "name": "Chair",
    "customer": { "id": "cust-3", "name": "Customer cust-3", "tier": "silver",
                  "region": { "name": "Region region-4" } } },
  { "id": "order-3", "name": "Lamp",
    "customer": { "id": "cust-2", "name": "Customer cust-2", "tier": "silver",
                  "region": { "name": "Region region-3" } } }
]
```

`items()` has one immutable map per input item, in input order, the same JSON a GraphQL query with
that selection would return for the item. Serialize it with any JSON mapper.

### Metadata

`metadata` goes to every backend call of the batch, as the headers of a GraphQL request would: a
tenant, a trace context, credentials.

```java
Metadata md = new Metadata();
Header tenant = record.headers().lastHeader("tenant");          // org.apache.kafka.common.header.Header
if (tenant != null) {
    md.put(Metadata.Key.of("x-tenant", Metadata.ASCII_STRING_MARSHALLER),
            new String(tenant.value(), StandardCharsets.UTF_8));
}
enricher.enrich(plan, values, md);
```

A background cache refresh triggered by the batch uses the same metadata.

> **No caller, no route checks.** The `Enricher` calls the backends directly with the metadata you
> give it. The GraphQL endpoint's route authorization does not run, and neither does an
> `UpstreamCredentialSource`, so no per-caller credentials are added: put whatever the backend needs
> (a service token, a tenant) in the metadata yourself. The caches are keyed by id alone, so an entity
> loaded for one tenant is served to every tenant that asks for that id; when a backend answers
> differently per tenant, use one cache per tenant or put the tenant in the key.

### A GraphQL operation in-process

To run a real GraphQL document in the same JVM (with its selection, arguments and route checks), call
Spring's `ExecutionGraphQlService` bean. The gateway wraps that bean so an operation run this way
reaches the backends as an HTTP request would: the principal comes from the Reactor security context,
and the caller's metadata and headers come from two keys of `GraphQlCallerContext`, put in the Reactor
context or in the request's GraphQL context:

```java
Metadata md = new Metadata();
md.put(Metadata.Key.of("x-tenant", Metadata.ASCII_STRING_MARSHALLER), tenant);

graphQlService.execute(request)
        .contextWrite(ctx -> ctx.put(GraphQlCallerContext.METADATA, md)
                .put(GraphQlCallerContext.HEADERS, Map.of("x-correlation-id", List.of(id))))
        .contextWrite(ReactiveSecurityContextHolder.withAuthentication(authentication));
```

- `METADATA` (`io.grpc.Metadata`) is copied onto every backend call. Its `x-principal` entry is
  dropped: the gateway always sends the authenticated principal, or `anonymous`. Its
  `authorization` entry, if any, is the caller's own credential.
- `HEADERS` (`Map<String, List<String>>`, names case-insensitive) stands in for the inbound request
  headers: its `Authorization` is the caller's credential when `METADATA` has none, and the headers
  listed in `shiguchi.client.forward-headers` (and the tracing headers) are forwarded, as for HTTP.
  Fetchers that read request headers see this map.

With neither carrying an `authorization`, an authenticated, non-anonymous caller's credential comes from
the `UpstreamCredentialSource` bean, if there is one (the BFF, a token exchange), through its
`authorizationWithoutRequest` method. A source that does not implement it fails the operation's backend
calls instead of sending them without a credential; see the
[security guide](security.md#extending-the-chain).

The operation runs as that caller even when the code calling it is itself serving an HTTP request:
the outer request's headers are not used. Operations that come in over HTTP or a WebSocket are
passed through unchanged.

### Per-item errors

A failed load does not fail the `Mono`. The join is `null` in the items that needed it, and
`failures()` lists, by input index, every failure that touched the item, so the rest of the batch is
written and only the affected records go to a dead-letter topic:

```java
EnrichResult r = enricher.enrich(plan, values).block();
for (int i = 0; i < r.items().size(); i++) {
    List<EnrichmentException> errors = r.failures().get(i);
    if (errors == null) {
        index(r.items().get(i));
    } else {
        EnrichmentException e = errors.get(0);
        deadLetter(records.get(i), e.path() + " key=" + e.key() + ": " + e.getCause());
    }
}
```

Each failure is an `EnrichmentException` with the join path (`ShopOrder.customer`), the key that failed
(null for a missing key under `FAIL`) and the cause, such as the `StatusRuntimeException` of the backend
call. A key the backend did not return is not a failure: the join is `null`, as in GraphQL. The map is
not capped: 10 000 records with one bad key give exactly the records with that key. `r.ok()` is true
when nothing failed.

Sort the failures before dead-lettering. `Status.fromThrowable(e).getCode()` finds the gRPC status in
the cause chain: `UNAVAILABLE`, `DEADLINE_EXCEEDED`, `RESOURCE_EXHAUSTED` and `ABORTED` mean the backend
is in trouble, not that the record is bad, so retry the batch instead of dead-lettering it, or an
outage empties the topic into the DLQ. The Kafka and Flink samples do this.

An id-list join (`repeated string author_ids`) with one failed id is `null`, not a list with the
failed author left out, so a partial list never reads as complete; the failure is listed. The GraphQL
endpoint does the same under `on-error: NULL`. An item with no list at all joins `[]`, also under
`onMissingKey(FAIL)`: an empty list is not a missing key.

## Caching across batches

The per-type cache of the GraphQL loaders applies to enrichment unchanged:

```yaml
shiguchi:
  graphql:
    data-loader:
      max-batch-size: 500
      cache:
        Customer:
          ttl: 10m
          max-size: 100000
          refresh-after: 8m
        Region:
          ttl: 1h
```

- Within a batch, each distinct key is loaded once per level of the plan.
- Across batches, a cached key costs nothing; a batch with new keys fetches only the misses.
- Failures and keys the backend did not return are never cached.
- The same type reached at two levels of one plan (an order's customer and its referrer's customer) is
  loaded once per level; the second level reads what the first one cached when the type has a cache.
- GraphQL requests and enrichment read and write the same entries.

To share the cache between instances (Redis), or to write to it when you learn of a change, see
[GraphQL DataLoader cache](caching.md#graphql-dataloader-cache).

## A headless application

A consumer needs the loaders, not an HTTP server. Start the application without one:

```yaml
spring:
  main:
    web-application-type: none
shiguchi:
  services:
    - name: shop
      host: shop
      port: 9090
      mode: DYNAMIC
```

or `new SpringApplicationBuilder(App.class).web(WebApplicationType.NONE).run(args)`. The gateway then
leaves out its HTTP routes and security filter chain (it defaults
`spring.cloud.gateway.server.webflux.enabled` to `false`; set it yourself to override), while the
services, the GraphQL schema, the loaders, the caches and the `Enricher` start as usual.

### Waiting for the schema

`SpringApplication.run` can return before every service is in the schema. A `DYNAMIC` or
`REST_DOWNSTREAM` backend that is not reachable at startup is tried again when the application is
ready and then in the background every `shiguchi.startup.retry-interval`. Until it loads, its types
are not in the schema, and `plan` throws `IllegalArgumentException` for them. Before you build plans,
wait on the `GraphQlSchemaReadiness` bean (EXPERIMENTAL):

```java
ConfigurableApplicationContext context = new SpringApplicationBuilder(App.class)
        .web(WebApplicationType.NONE)
        .run(args);
context.getBean(GraphQlSchemaReadiness.class).await(Duration.ofSeconds(30)); // throws on timeout
EnrichmentPlan plan = context.getBean(Enricher.class).plan("Order").select("id").build();
```

- `await(timeout)` blocks until the schema is ready. When the timeout passes first, it throws
  `IllegalStateException` naming the services that have not loaded. `ready()` is the non-blocking
  form, a `Mono<Void>` that completes once and never errors, so give it a timeout. Use `isReady()` to
  check without waiting, and `pending()` to list the services not loaded right now.
- Ready means every service under `shiguchi.services` has loaded and the schema has been rebuilt
  with it, batch loaders included. A plan built once `await` returns can join through all of them.
  With nothing to wait for, the schema is ready at once. `STATIC` and `PB_FILE` services load
  while the context starts, so with only those it is already ready when `run` returns.
- With [discovery auto-registration](service-discovery.md#registering-services-from-the-registry)
  on, it also waits for the first registry sync, which runs once the application is ready, and then
  for every service that sync routes. Until that sync has listed the registry, `pending()` names
  `discovery (first registry sync)`; if the listing fails, it keeps waiting. A service the registry
  lists only later is not waited for, and one the registry drops before it loads stops being waited
  for.
- Readiness is latched: once ready, it stays ready. A backend lost later shows up as failed loads,
  on the `shiguchi` health indicator and on the readiness probe, not here. The probe is for traffic
  routing and changes both ways; this API is for code that starts once and must not start early,
  such as a Lambda init phase before its SnapStart snapshot or a stream operator before its first
  record.
- `await` blocks the calling thread, so do not call it on an event-loop thread.

### Threading

`enrich` does its work on the thread that subscribes and on the gRPC transport's threads. Do not block
a thread that must keep polling. With Kafka's poll loop, either block in the loop (which pauses the
poll, the simplest way to apply back-pressure, provided the batch finishes within `max.poll.interval.ms`)
or move the work to a scheduler of your own and commit when it completes:

```java
Scheduler enrichScheduler = Schedulers.newBoundedElastic(4, 1000, "enrich");

enricher.enrich(plan, values, md)
        .subscribeOn(enrichScheduler)
        .flatMap(result -> bulkIndex(result))      // write the batch
        .doOnSuccess(done -> commitOffsets(batch)) // commit only after the write
        .block(Duration.ofMinutes(2));
```

## A Kafka loop

The [`sample-enrich-kafka-opensearch`](../../samples/sample-enrich-kafka-opensearch/README.md) sample
is a complete consumer: a headless application that polls a batch of protobuf `Book` records,
enriches it with one plan, writes the enriched documents to OpenSearch with one `_bulk` request,
sends the failed records to a dead-letter topic and commits the offsets only after the bulk request.
In outline:

```java
while (running) {
    ConsumerRecords<String, byte[]> batch = consumer.poll(Duration.ofSeconds(1));
    if (batch.isEmpty()) continue;
    List<Book> books = new ArrayList<>();
    for (ConsumerRecord<String, byte[]> record : batch) {
        books.add(Book.parseFrom(record.value()));  // one that does not parse is dead-lettered instead
    }
    EnrichResult r = enricher.enrich(plan, books).block(Duration.ofSeconds(30));
    if (anyTransient(r.failures())) throw retryBatch(); // backend down: seek back, nothing written
    bulk(r.items(), r.failures().keySet());     // JSON-shaped maps, every book that enriched cleanly
    deadLetter(batch, r.failures());            // the others, with their original bytes and errors
    consumer.commitSync();                      // after the write: at-least-once
}
```

The messages go to `enrich` as they are, with no conversion to maps first. With
`sample.kafka.format=json` the sample reads JSON values instead and passes the parsed maps; the plan
and the output are the same.

Other runtimes: [`sample-enrich-lambda`](../../samples/sample-enrich-lambda/README.md) (an SQS batch
with partial batch responses) and [`sample-enrich-flink`](../../samples/sample-enrich-flink/README.md).

## Keeping enriched data fresh

An enriched document copies the customer's name. When the customer changes, two things go stale: the
cached customer and every document already written with the old name.

**The cache.** Put the new entity in the cache as soon as you learn of it, so the next batch is
enriched with it, or evict it so the next batch reloads it:

```java
@Autowired DataLoaderCaches caches;

caches.put("Customer", updated.getId(), updated);   // a protobuf message or a JSON-shaped map
caches.evict("Customer", "cust-2");
caches.evictAll("Customer");
```

`DataLoaderCaches` writes the same per-type layer the loaders read, under either cache provider. On a
type without a cache entry every method is a no-op that returns `false`; `isCached(type)` tells.

**What was already written.** A plan built with `trackDependencies()` (or `withDependencies()` on a
selection plan) lists, per item, every entity it was built from, at every level, found or not:

```java
EnrichmentPlan plan = enricher.plan("ShopOrder")
        .select("id", "name")
        .join("customer", c -> c.select("name").join("region", r -> r.select("name")))
        .trackDependencies()
        .build();

EnrichResult r = enricher.enrich(plan, values).block();
Set<EntityRef> deps = r.dependencies().get(0);
// [ENTITY:Customer/cust-2, ENTITY:Region/region-3]
```

Store them with the document (a `deps` keyword field such as `Customer:cust-2`) and a change to one
entity becomes a query: in the sample, an `author-updates` record puts the new author in the cache and
runs one OpenSearch `_update_by_query` over the documents whose `deps` contain it. An `EntityRef` has a
`kind()`, a `name()` and an `id()`:

- `ENTITY` (`EntityRef.entity(type, id)`): one entity; the name is the GraphQL type name, the name
  `DataLoaderCaches` uses.
- `GROUP` (`EntityRef.group(loaderName, parentKey)`): the children of a one-to-many join under one
  parent; the name is the loader name (`Book#by:authorId`), the id the parent key. The children
  themselves are listed as `ENTITY` too.
- `CUSTOM` (`EntityRef.custom(joinName, key)`): a key of a `joinWith` loader.

Tracking costs a set per item, so it is off by default.

An `_update_by_query` races the batches still in flight: a batch that loaded the old entity before
the cache was updated, and whose write lands after the update, writes the old value back. Run the
update again once the longest batch time has passed, or route a root and its entities' changes through
one consumer in order.

## An enrichment view

When the sink cannot run a query over `deps` (a cache, a topic, a store without update-by-query),
`EnrichmentView` (EXPERIMENTAL) keeps the dependency index itself and re-emits the affected roots. It
takes a stream of roots, optional root deletes, and a stream of `Change`s per related type, and gives
one `Flux<Enriched>`:

```java
EnrichmentView view = EnrichmentView.builder(enricher, plan)
        .roots(orders)                                  // Flux of messages or maps, each with an id
        .rootDeletes(deletedOrderIds)                   // Flux<String>
        .changes("Customer", customerChanges)           // Flux<Change>: upsert(id, entity[, version]) or delete(id[, version])
        .changes("Region", regionChanges)
        .versionField("ShopOrder", "updatedAt")         // optional, JSON name: numbers or RFC 3339 timestamps
        .versionField("Customer", "version")
        .index(new RedisDependencyIndex(redis))         // default: in memory
        .build();

view.output().subscribe(e -> {                                // never completes: don't blockLast() on it
    if (e.failed()) deadLetter(e.rootId(), e.failures());      // gave up after retrying; the sink keeps its copy
    else if (e.deleted()) sink.delete(e.rootId(), e.version());
    else if (e.ok()) sink.upsert(e.rootId(), e.item(), e.version());
    else partial(e);                                           // permanent join failures: your call, see Failures
});
view.overflow().subscribe(o -> log.warn("{} feeds {} roots: rebuild them offline", o.ref(), o.dependents()));
```

- **Roots** are enriched in batches (`pageSize`, default 500, or every `coalesce`, default 1 s) and
  each root's dependencies replace its previous ones in the index. A root that is not a message of the
  plan's type, or has no id field (`idField`, default `id`), is skipped and counted.
- **Changes** update the DataLoader cache first (`put` for an upsert, `evict` for a delete). Changes
  that arrive within one `coalesce` window are merged per entity, keeping the highest version, so a
  burst on one customer re-enriches each of its roots once; a change older than one already applied
  to the entity is skipped. The roots built from the entity, at any depth, are refetched and enriched
  again, page by page. A change is gathered for one `coalesce` window and its roots for another, so it
  reaches the output after up to about two windows plus the enrichment. The dependents are streamed as
  the lanes take them, so memory stays bounded however many roots an entity feeds; a root reached from
  two changed entities is re-enriched once within a window of `pageSize` ids (more than once beyond
  it, which is harmless). Each page read is retried on its own (`retry`); an entity whose reads keep
  failing is logged and counted (`failed.propagations`), and the roots not reached wait for its next
  change or a `reenrichAll()`.
- **Other change kinds.** `changes("Customer", ...)` names an `ENTITY` type. For the children of a
  one-to-many join use `changes(EntityRef.Kind.GROUP, "Book#by:authorId", ...)` (a change's id is the
  parent key, sent when a child is added or removed), and for a `joinWith` join
  `changes(EntityRef.Kind.CUSTOM, "stock", ...)`.
- **Ordering.** Everything that touches one root (its upserts, its delete, the re-enriches changes
  cause) runs in order on one of `partitions` lanes (default 16) keyed by the root id. A change that
  lands while the root is being enriched makes the view enrich it again when the first enrichment
  completes.
- **Failures.** A failing batch is retried (`retry(maxRetries, minBackoff)`, default 3 times from
  100 ms); when it keeps failing, its roots are tried one by one, and a root that still fails comes out
  as `Enriched.failed`, with `failures()` saying why, for a dead-letter queue. A join that fails
  inside an enrichment is sorted by `retryOn(predicate)`, which sees the backend's error. A
  *transient* failure (by default a gRPC `UNAVAILABLE`, `DEADLINE_EXCEEDED`, `RESOURCE_EXHAUSTED` or
  `ABORTED`, or any error other than an `IllegalArgumentException`, `IllegalStateException`,
  `NullPointerException` or `ClassCastException`) is retried with the same backoff, and a root that
  still fails comes out as `Enriched.failed` with its index entry left as it was: during an outage the
  sink keeps the last complete document instead of receiving one with the customer missing. A
  *permanent* failure (a missing key, `NOT_FOUND`, `PERMISSION_DENIED`) comes out at once as an
  enriched root whose `failures()` is not empty. Upserting it writes a document with that join
  missing; the example routes it to `partial(e)` so you choose: upsert it, keep the old document, or
  dead-letter it. The output does not terminate on a bad root or a backend outage.
- **The output never completes.** `output()` runs until it is cancelled, even when the root and
  change streams are finite, because `reenrichAll()` and the plan migration feed it too. Subscribe to
  it; never `blockLast()` it. In a test, take the elements you expect (`take(n)`, `StepVerifier`
  with `thenCancel()`).
- **Refetching a root** goes through, in this order: `rootLoader(BatchLoader)`, the `Enricher`'s
  loader for the plan's root type (a type with a GraphQL batch loader), or a `RootStore`
  (`InMemoryRootStore`, `RedisRootStore`) that keeps every ingested root. With none of them `build()`
  fails. A root the loader no longer returns is gone: it is counted (`missing.roots`), removed from the
  index and the store, and emitted as `Enriched.deleted` with a null version. The store keeps a copy
  version-conditionally, like the index: an upsert older than the stored copy is dropped and counted
  as stale, so a late v1 never replaces v2 and a later change re-enriches from v2.
- **Versions.** `Enriched.version()` is the root's version field, else the version of the root change
  behind it, so write with an external version (`version_type=external_gte` in OpenSearch) and an
  older result that arrives late is dropped. A dependency's version is folded in (the latest wins)
  only when it and the root's are both RFC 3339 timestamps: two clocks of one kind. A counter on a
  customer is never compared with a timestamp on an order. The root's version also orders the index
  writes, so a stale result never replaces a newer one. A version field is named by its JSON or proto
  name and has to be among the plan's selected fields (`select`). Key it by the type name, or the join name for a
  `joinWith` join.
- **Fan-out.** An entity that more than `maxFanOut` roots (default 100 000) were built from is not
  re-enriched inline: the view emits an `Overflow` on `overflow()` and moves on.
- **Deletes.** A root delete (`rootDeletes`, or a `Change.delete(id, version)` on `rootChanges`)
  removes the root from the index and the store and emits `Enriched.deleted(rootId, version)`. It
  leaves a tombstone, so a re-enrich of the same root that lands after the delete, or a write at an
  older version, is rejected instead of bringing the root back. Only a newer upsert revives it.
  Tombstones expire after 24 hours by default (`new InMemoryDependencyIndex(ttl)`,
  `new RedisDependencyIndex(redis, prefix, ttl)`): keep that longer than a delete can race a
  re-enrich.
- **Changing the plan.** The index is kept per plan fingerprint (`fingerprint()`, a hash of the
  plan's joins; adding a kept field does not change it). With `name("orders")`, the view records its
  fingerprint under that name when `output()` is subscribed, and when the recorded one differs, it
  re-enriches every root of the previous plan under the new one, a page at a time, waiting for each
  page's roots to come out of `output()`. Only when every root came out (enriched, deleted, or with
  permanent failures) does it drop the old entries and retire the old plan. If a root comes out
  `failed`, or the instance stops midway, the old entries stay and the next start resumes the
  migration from the beginning. An instance still on the old plan (a rolling deploy) sees that a
  newer plan is registered and does not migrate back, but until it stops it keeps writing the roots
  it ingests to the old plan's index: once the rollout is done, run `reenrichFrom(oldFingerprint)`
  if old instances ingested after the migration finished. `reenrichFrom(oldFingerprint)` is the
  same migration by hand (it needs `output()` subscribed, and returns the number of roots
  re-enriched), and `reenrichAll()` queues every root under the current plan and returns the number
  queued. Both pace themselves at `reenrichPerSecond` (default 1 000) and send the results to
  `output()`.
- **No caller.** The view's loads run with its `metadata(...)`, not a caller's, so like the
  `Enricher` they skip the route authorization and the per-caller upstream credentials. The plan is
  fixed when the view is built.

`RedisDependencyIndex` and `RedisRootStore` (package `dev.appiaworks.shiguchi.graphql.redis`) let
several instances share the index and the stored roots. Each replace or remove of one root is one Lua script, atomic and version-conditional, so two
instances, or two views on the same plan, can write the same root without losing the newer result.
Give each view its own `RedisRootStore` name. On Redis Cluster, all of one plan's index keys share a
hash tag, so they live in one slot, on one shard. The replace and remove scripts update the
`:rev:<entity>` keys of entities they read from the index at run time, keys they cannot declare up
front; that works on Redis Cluster because those keys carry the same hash tag, but a
Redis-compatible server or proxy that only lets a script touch its declared keys is not supported
(see [Caching](caching.md#where-the-caches-live)).

## Performance

`EnrichmentBenchmark` in `shiguchi-benchmarks` runs the plan above next to the GraphQL query with the
same selection, on the same gateway and backend (`orders x distinct customers`, 10 regions):

```
./gradlew :shiguchi-benchmarks:jmh -Pjmh.includes='EnrichmentBenchmark'
```

The plan skips parsing, validation, per-field fetchers and DataLoader dispatch, and works on the
records in hand rather than a list response. With a warm cache it makes no backend call at all.

One indicative run (laptop, JDK 25, one fork, short iterations, so read the ratios rather than the
absolute numbers; µs per batch, cache off):

| orders x customers | plan | plan, `trackDependencies()` | GraphQL query, same selection | GraphQL, list only (no joins) |
| --- | --- | --- | --- | --- |
| 500 x 5 | 1 592 | 1 687 | 5 519 | 1 667 |
| 500 x 500 | 2 277 | 2 261 | 6 163 | 1 593 |
| 10 000 x 100 | 27 059 | 28 726 | 117 681 | 29 356 |

The joined plan costs about what the GraphQL query costs to return the orders alone, and dependency
tracking adds a few percent.
