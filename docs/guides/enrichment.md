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
        .include("id", "name")                      // fields to keep (JSON or proto names)
        .join("customer", c -> c                     // a relationship field, as GraphQL names it
                .include("id", "name", "tier")
                .join("region", r -> r.include("name")))
        .onMissingKey(EnrichmentPlan.MissingKey.SKIP) // the default
        .maxBatch(200)                               // at most 200 ids per call for this plan
        .build();
```

- `join` names a relationship field exactly as the GraphQL schema has it: from `resolves_type`
  (`customer_id` gives `customer`), `resolves_many` (`books`), a YAML `relationships` entry or a
  `RelationshipDefinition` bean. See [How the pieces combine](graphql-annotations.md#how-the-pieces-combine).
- Without `include`, every field of the type is kept; `includeAll()` says so explicitly next to joins.
- `build()` checks every field and relationship against the descriptors and throws
  `IllegalArgumentException` listing the known names when one does not exist, so a typo fails at
  startup, not on the first batch.
- A plan is immutable and thread-safe: build it once and use it for every batch.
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
        .include("sku", "qty")
        .joinWith("stock", stock, "sku", s -> s.include("available"))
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
writes them, `customerId`), which is what a JSON Kafka value deserializes to:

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
md.put(Metadata.Key.of("x-tenant", Metadata.ASCII_STRING_MARSHALLER), record.headers().lastHeader("tenant"));
enricher.enrich(plan, values, md);
```

A background cache refresh triggered by the batch uses the same metadata.

### Per-item errors

A failed load does not fail the `Mono`. The join is `null` in the items that needed it, and
`failures()` lists, by input index, every failure that touched the item, so the rest of the batch is
written and only the affected records go to a dead-letter topic:

```java
EnrichResult r = enricher.enrich(plan, values).block();
for (int i = 0; i < r.items().size(); i++) {
    List<Throwable> errors = r.failures().get(i);
    if (errors == null) {
        index(r.items().get(i));
    } else {
        EnrichmentException e = (EnrichmentException) errors.get(0);
        deadLetter(records.get(i), e.path() + " key=" + e.key() + ": " + e.getCause());
    }
}
```

Each failure is an `EnrichmentException` with the join path (`ShopOrder.customer`), the key that failed
(null for a missing key under `FAIL`) and the cause, such as the `StatusRuntimeException` of the backend
call. A key the backend did not return is not a failure: the join is `null`, as in GraphQL. The map is
not capped: 10 000 records with one bad key give exactly the records with that key. `r.ok()` is true
when nothing failed.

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
is a complete consumer: a headless application that polls a batch of order records, enriches it with
one plan, writes the enriched documents to OpenSearch with one `_bulk` request, sends the failed
records to a dead-letter topic and commits the offsets only after the bulk request. In outline:

```java
while (running) {
    ConsumerRecords<String, String> batch = consumer.poll(Duration.ofSeconds(1));
    if (batch.isEmpty()) continue;
    List<Map<String, Object>> values = parse(batch);
    EnrichResult r = enricher.enrich(plan, values).block(Duration.ofMinutes(2));
    bulk(r.items(), r.failures().keySet());     // every record that enriched cleanly
    deadLetter(batch, r.failures());            // the others, with their errors
    consumer.commitSync();                      // after the write: at-least-once
}
```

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
        .include("id", "name")
        .join("customer", c -> c.include("name").join("region", r -> r.include("name")))
        .trackDependencies()
        .build();

EnrichResult r = enricher.enrich(plan, values).block();
Set<EntityRef> deps = r.dependencies().get(0);
// [EntityRef[type=Customer, id=cust-2], EntityRef[type=Region, id=region-3]]
```

Store them with the document (a `deps` keyword field such as `Customer:cust-2`) and a change to one
entity becomes a query: in the sample, an `author-updates` record puts the new author in the cache and
runs one OpenSearch `_update_by_query` over the documents whose `deps` contain it. `EntityRef.type` is
the GraphQL type name, the name `DataLoaderCaches` uses. For a one-to-many join it is the loader name
(`Book#by:authorId`) with the parent key as `id`, and for a `joinWith` join it is the join's name.
Tracking costs a set per item, so it is off by default.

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

view.output().subscribe(e -> {
    if (e.deleted()) sink.delete(e.rootId());
    else sink.upsert(e.rootId(), e.item(), e.version());   // e.failures() lists what could not be joined
});
view.overflow().subscribe(o -> log.warn("{} feeds {} roots: rebuild them offline", o.ref(), o.dependents()));
```

- **Roots** are enriched in batches (`pageSize`, default 500, or every `coalesce`, default 1 s) and
  each root's dependencies replace its previous ones in the index. A root without an id field
  (`idField`, default `id`) fails the stream.
- **Changes** update the DataLoader cache first (`put` for an upsert, `evict` for a delete). Changes
  that arrive within one `coalesce` window are merged per entity, keeping the highest version, so a
  burst on one customer re-enriches each of its roots once. The roots built from the entity, at any
  depth, are refetched and enriched again, page by page.
- **Refetching a root** goes through, in this order: `rootLoader(BatchLoader)`, the `Enricher`'s
  loader for the plan's root type (a type with a GraphQL batch loader), or a `RootStore`
  (`InMemoryRootStore`, `RedisRootStore`) that keeps every ingested root. With none of them `build()`
  fails. A root the loader no longer returns is skipped and counted.
- **Versions.** `Enriched.version()` is the highest version among the root and every entity it was
  built from, and at least the version of the change that triggered it, so a sink can drop an older
  write that arrives late. A version field is named by its JSON name (`updatedAt`, not
  `updated_at`) and has to be in the plan's `include`s. Key it by the type name, or the join name for
  a `joinWith` join.
- **Fan-out.** An entity that more than `maxFanOut` roots (default 100 000) were built from is not
  re-enriched inline: the view emits an `Overflow` on `overflow()` and moves on.
- **Tombstones.** A root delete removes the root from the index and the store and emits
  `Enriched.deleted(rootId)`.
- **Changing the plan.** The index is kept per plan fingerprint (`fingerprint()`, a hash of the plan;
  `fingerprint(String)` sets your own). After a deploy with a new plan, `reenrichFrom(oldFingerprint)`
  re-enriches every root indexed under the old plan and removes the old entries, at most
  `reenrichPerSecond` (default 1 000); `reenrichAll()` does the same under the current plan.

`RedisDependencyIndex` lets several instances share the index. Its updates are not atomic, so give
each root to one instance at a time, for example by partitioning the topic by root id. `EntityRef`
types follow the dependency rules above: the type name, the loader name for a one-to-many join, the
join name for `joinWith`.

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
