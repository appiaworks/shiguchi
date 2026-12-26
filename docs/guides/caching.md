# Caching

The gateway can save work at five points, each opt-in and independent:

| Layer | Saves | Configured by |
| --- | --- | --- |
| [HTTP caching headers](#http-caching-headers) | the whole request, for clients and CDNs that honour them | `services[].cache` rules, or the proto's `cache_ttl_seconds` |
| [Response cache](#the-response-cache) and [request coalescing](#request-coalescing) | the backend call | `rest.response-cache`, `rest.coalesce-requests` |
| [Resource etags](#resource-etags-aip-154) | the response body, and lost updates | `rest.resource-etags` |
| [Compression](#compression) | bandwidth | `rest.compression` |
| [GraphQL document cache and persisted queries](#graphql-document-cache-and-persisted-queries) | parsing and validation, request size | `graphql.document-cache`, `graphql.persisted-queries` |
| [GraphQL response cache](#graphql-response-cache) | the engine run and every backend call of a repeated query | `graphql.response-cache`, with the proto's `cache_ttl_seconds` |
| [GraphQL DataLoader cache](#graphql-dataloader-cache) | the relationship loads of entities already loaded, for GraphQL, Federation and enrichment | `graphql.data-loader.cache.<Type>`, `graphql.data-loader.cache-provider` |

Everything here applies to unary REST routes. Streams, downloads, merged pages and gRPC-Web are
never cached or compressed by the gateway.

The response caches and the DataLoader cache keep their entries in memory on each instance by
default, or in a Spring `CacheManager` (Redis, ...) shared by every instance: see
[Where the caches live](#where-the-caches-live).

## HTTP caching headers

A method becomes cacheable through a rule on its service, or through the `cache_ttl_seconds`
field of its `(shiguchi.method)` proto option. A rule wins over the proto option:

```yaml
shiguchi:
  services:
    - name: catalog
      cache:
        - methods: [GetBook, "List*"]       # glob patterns, as include-methods
          ttl: 60s                          # Cache-Control: max-age; 0 = uncacheable
        - methods: [GetCountryList]
          ttl: 1h
          visibility: PUBLIC                # AUTO (default) | PRIVATE | PUBLIC
          shared-max-age: 6h                # s-maxage, for shared caches only
          stale-while-revalidate: 5m
```

The first matching rule applies. A method matching none keeps its proto TTL with the defaults
(`AUTO`, no `s-maxage`, no `stale-while-revalidate`).

### Visibility

`visibility` decides who may store the response.

- **`AUTO`** (the default) sends `private` whenever the request names its caller: an authenticated
  principal, or an `Authorization` or `Cookie` header. Otherwise it sends no directive. A shared
  cache only refuses on its own to store a response to a request that carries `Authorization`. It
  would happily hand one cookie- or API-key-authenticated user's answer to the next caller, so
  without `private` a per-user response is not safe behind a CDN.
- **`PRIVATE`** always sends `private`: browsers may keep the response, shared caches may not.
- **`PUBLIC`** always sends `public`. Use it only for responses that are the same for everybody:
  any cache may then serve one to anyone, credentials or not. `s-maxage` is only sent for
  responses a shared cache may store.

### What a cacheable response carries

- `Cache-Control` as above.
- `Vary: X-Fields`, since the field projection header selects a different body for the same URL.
  `Accept` is added when a non-JSON codec (Avro, ...) is installed, and `Accept-Encoding` when the
  body is large enough for [compression](#compression).
- A strong `ETag`: the first 128 bits of a SHA-256 over the exact bytes sent. A request whose
  `If-None-Match` names it (or `*`) is answered `304 Not Modified` with no body. A tag weakened by
  an intermediary (`W/"…"`) still matches, since `If-None-Match` uses weak comparison. The call to
  the backend still happens: the tag saves the body on the wire, not the work behind it. To save
  the work too, turn on the response cache.

## The response cache

```yaml
shiguchi:
  rest:
    response-cache:
      enabled: true
      max-size: 64MB        # total bodies kept; least recently used go first
      max-entry-size: 1MB   # larger bodies are served, not kept
      provider: SHIGUCHI    # or SPRING: a Spring cache shared by every instance
```

With it on, a `GET` (or `HEAD`) of a unary route with a cache policy is answered from memory while
the entry is fresh. A rule's `server-cache: false` keeps its methods out while still sending the
headers. `server-cache: true` puts them in even with `enabled: false`.

**The key** is everything that can change the answer: the method, the raw path, every query
parameter with all its values, `X-Fields`, the request body if a GET has one, and the response
format. Unless the policy is `PUBLIC`, the key also includes the caller's forwarded identity: the
principal, `Authorization`, and every `client.forward-headers` value. Tracing headers, which differ
on every request, are left out. Two callers therefore never share an entry unless the rule says the
answer is the same for everybody. This holds for callers authenticated by a session cookie too: the
principal and the session's token are in the key, so two signed-in users never see each other's body.

**Authorization runs first.** The lookup happens after the authorizer, so a caller who may not call
the method never reads its cached answer.

**What is kept:** only 200 responses, never one that sets a cookie, never one larger than
`max-entry-size`. Forwarded backend headers (`forward-response-headers`) are stored with the entry.

**Freshness:** an entry lives for the rule's `ttl`. With `stale-while-revalidate`, it is still
served for that long past the TTL while one background call fetches a fresh copy. Callers never
wait on the refresh.

**Invalidation:** entries also go when any of these happen:

- a successful `POST`, `PUT`, `PATCH` or `DELETE` on the same path;
- the schema reloads;
- `DELETE /actuator/gateway-cache` (everything) or `DELETE /actuator/gateway-cache/{service}` (one
  service's entries).

With the default provider each gateway replica has its own cache and there is no cross-instance
invalidation, so keep TTLs to what a replica may serve stale. With `provider: SPRING` the replicas
share one cache and a write on any of them drops the path for all
([Where the caches live](#where-the-caches-live)).

**Observability:** cached and coalesced answers carry `Cache-Status` ([RFC 9211]):

| `Cache-Status` | Meaning |
| --- | --- |
| `shiguchi; hit` | served from the cache; `Age` says how old it is |
| `shiguchi; hit; detail=stale` | served stale while a refresh runs |
| `shiguchi; fwd=miss; stored` | this request's own backend call, now cached |
| `shiguchi; fwd=miss; collapsed` | another request's in-flight call, joined |

Other ways to see the cache:

- `GET /actuator/gateway-cache` reports the provider, entries, weight, hits, misses, stale serves,
  coalesced requests and store errors (expose it with
  `management.endpoints.web.exposure.include=gateway-cache`). Under `SPRING` the shared cache's size
  is not known, so `entries` and `weightBytes` are left out, and the two `DELETE` calls answer `-1`
  (they drop the entries without counting them).
- The counter `shiguchi.rest.response.cache` has a `result` tag with the same four outcomes.

[RFC 9211]: https://www.rfc-editor.org/rfc/rfc9211

## Request coalescing

```yaml
shiguchi:
  rest:
    coalesce-requests: true
```

Identical concurrent `GET`s of a unary route share one backend call. The second and later callers
wait for the first caller's answer instead of sending their own. "Identical" means the same
response-cache key, caller identity included, so no caller ever receives another caller's answer.
This is independent of the response cache and needs no cache policy. The response cache always
coalesces its own misses, which is what keeps a popular entry's expiry from sending a burst of
calls to the backend.

A caller that disconnects does not cancel the shared call: the others are still waiting for it.

## Resource etags (AIP-154)

```yaml
shiguchi:
  rest:
    resource-etags: true
```

For resources that carry a string field `etag`, as [AIP-154] describes:

- A response whose message has a top-level `etag` sends it as the `ETag` header, quoted. `W/abc`
  becomes `W/"abc"`. This replaces the hash tag. The backend's own version is a better validator,
  and it applies whether or not the route declares a cache policy. `If-None-Match` on a `GET`
  gets a 304 when it matches.
- An `If-Match` header fills the request's `etag` field, without quotes. That is the top-level
  `etag` (AIP-135 deletes) or the `etag` of the message the route's `body` names (AIP-134 updates,
  `body: "book"` → `book.etag`). A body that already carries a different etag is a 400. So is an
  `If-Match` naming more than one tag, since the field holds one. `If-Match: *` sets nothing.
- When the caller sent `If-Match`, a backend answer of `ABORTED` (AIP-154's stale-etag code) or
  `FAILED_PRECONDITION` becomes **412 Precondition Failed**.

The backend does the comparison, since only it knows the current version. The gateway just carries
the tag between HTTP and the message. Store etag values unquoted: the gateway adds quotes for the
header and strips them from `If-Match`.

[AIP-154]: https://google.aip.dev/154

## Compression

```yaml
shiguchi:
  rest:
    compression:
      enabled: true
      min-size: 1KB
      mime-types: [application/json, "text/*"]   # +json types count as application/json
```

The gateway gzips a unary body when the caller's `Accept-Encoding` allows gzip and the body is at
least `min-size`. It adds `Vary: Accept-Encoding` to every response eligible for compression,
whether or not this caller got gzip. The compressed form gets its own strong tag: `"abc"` becomes
`"abc-gzip"`, because they are different bytes. A cached entry keeps its gzip form after the first
time it is sent. Under a `SPRING` response cache the entry stores both tags and the gzip form, so
every instance serves the same bytes under the same tag without compressing them again.

Prefer this to Spring Boot's `server.compression`. That one compresses after the gateway has tagged
the body, so the gateway sends its hash tags weak (`W/"…"`) when it is on, since it can no longer
promise byte identity. It also recompresses every cache hit.

## GraphQL document cache and persisted queries

```yaml
shiguchi:
  graphql:
    document-cache:
      enabled: true
      max-entries: 2000
      expire-after-access: 1h
    persisted-queries:
      enabled: true
      max-entries: 1000
      expire-after-access: 1h
```

**The document cache** keeps each query text's parsed and validated document, so a repeated query
skips both. Validation errors are kept too, so a broken query is not re-validated on every attempt.

**Automatic persisted queries** (the Apollo protocol) let a client send the SHA-256 of its query in
`extensions.persistedQuery` instead of the text:

1. The first time, the gateway answers `PersistedQueryNotFound`.
2. The client resends the request with the text, which registers it.
3. From then on, the hash alone runs the query.

This cuts request size for large queries. When the text arrives with a hash, the gateway checks
that the hash is the text's SHA-256 (hex, case-insensitive) and refuses a mismatch with a
`PersistedQueryIdInvalid` error, so a client cannot register its own query under another query's
hash. This holds for every request that carries text, including one for a hash already registered.
A query that fails to parse or validate is not registered.

Both caches are emptied whenever the schema reloads. A validation result is only true of the schema
it ran against: kept across a reload, a query using a field a backend just dropped would pass
validation and fail in a data fetcher. That is the difference from DGS's own
`dgs.graphql.preparsedDocumentProvider` and `dgs.graphql.apq`, which do not know when the gateway's
schema changes. Leave those off when using these.

## GraphQL response cache

```yaml
shiguchi:
  graphql:
    response-cache:
      enabled: true
      max-entries: 2000            # whole responses kept; least recently used go first
      max-size: 64MB               # approximate JSON bytes of all of them
      max-entry-size: 1MB          # a larger response is served but not stored
      stale-while-revalidate: 0s   # serve an expired entry this long while one refresh runs
      vary-by-principal: true      # one entry per caller
      vary-headers: [X-Tenant]     # request headers whose values join the key
      provider: SHIGUCHI           # or SPRING: a Spring cache shared by every instance
```

With it on, a query is answered from memory while its entry is fresh, without running the engine
or calling a backend. A query is cacheable when every one of its root fields resolves to a method
with `cache_ttl_seconds` in its `(shiguchi.method)` option; the entry lives for the smallest of
those TTLs. One root field without a TTL, an introspection field included, keeps the whole query
out. `services[].cache` rules are REST only and play no part here.

**The key** is the document text, the operation name, the variables in canonical form (the order
of their fields does not matter), the values of the `vary-headers`, and, by default, the caller:
the authenticated principal's name and granted authorities, or `anonymous`. Authorities are in the
key because a resolver may answer differently by role. `vary-by-principal: false` shares entries between callers, for schemas whose
answers are the same for everyone. A root field whose method declares `auth_scopes` or `authz` rules is
keyed per caller whatever the setting, and so is every field while a custom `GatewayAuthorizer` or any
`GatewayPolicy` bean is present, or any batch loader's route has `auth_scopes` or `authz` rules (a query
may reach it through a relationship): a hit is served before those checks run, so a shared entry would
skip them for the second caller. (REST needs no such rule: its cache is read after authorization.) A hit for the same
caller still skips the authorizer and policies until the entry expires. A response is stored only when it has data and no errors; one with
errors is returned and forgotten.

**Bounds.** An entry's size is the approximate length of its `data` and `extensions` as JSON; the
heap it takes is larger. A value of a type the gateway does not produce (your own object in
`extensions` or behind a JSON scalar) counts as 16, whatever it holds. A response over `max-entry-size` is returned and not stored, under either
provider. With the default provider `max-entries` and `max-size` both apply (a small entry counts as
at least `max-size / max-entries`), and an entry is dropped once past its TTL and stale window. With
`provider: SPRING` the cache manager bounds and expires the entries.

**Single-flight.** While a query is running, further requests with the same key wait for that one
execution instead of starting their own, and each gets its own response from its result. They
skip what runs after the cache, the authorizer and policies included, as a hit does. There is no
setting to turn this off. A response with data and no errors is shared, also one too large to
store: when the execution fails or answers with errors, each waiter runs the query itself. A caller that
disconnects leaves the others waiting, and the execution is cancelled once all of them have. A
mutation detaches the queries in flight on its services, and a schema reload detaches all: later
requests do not join them and, with the default provider, their results are not stored. Callers
already waiting still receive them. This is per replica, under `provider: SPRING` too.

**Invalidation.** A mutation always runs, then evicts every entry built from the gRPC services
behind its root fields. A mutation whose root selection the cache cannot read (a fragment spread
at the root) empties the cache. A schema reload empties it too. With the default provider each gateway replica
has its own cache; with `provider: SPRING` the replicas share one, and a mutation on any of them
evicts for all ([Where the caches live](#where-the-caches-live)). Subscriptions and requests over
WebSocket are never cached.

**Stale-while-revalidate** serves an expired entry for that long past its TTL while one background
refresh runs under the caller's security context. The first caller to find the entry expired
triggers the refresh; the others keep getting the stale copy until the new one lands.

**Observability.** Every answered query carries `Cache-Status` (RFC 9211): `shiguchi; hit`,
`shiguchi; hit; detail=stale`, `shiguchi; fwd=miss; stored`, `shiguchi; fwd=miss` or
`shiguchi; fwd=miss; collapsed` (another request's execution, joined). A hit also carries `Age`.
The counter `shiguchi.graphql.response.cache` is tagged `result` = `hit`, `stale`, `miss` or
`coalesced`.

Unlike the DataLoader cache (`data-loader.cache.<Type>`), which keeps single entities by id across
requests (it covers every by-id loader, gRPC and REST (`rest-batch-loaders`) alike, and the
Federation `_entities` loads, which go through the same loader; a one-to-many `group_by` loader is
never cached; shared by all callers, so only for types that are the same for everyone; the parent field
was authorized before it loads), this keeps the whole response of a query. The two compose: a miss here still benefits
from warm loaders.

## GraphQL DataLoader cache

Relationship loads (`Order.customer`, a Federation `_entities` reference, a join of an
[enrichment plan](enrichment.md)) go through one batch loader per type. Without a cache entry each
GraphQL request, and each `enrich` call, loads its keys again. With one, entities of that type are
kept by id and served without a backend call until they expire. The cache is shared: what a GraphQL
request loaded, an enrichment batch reads, and the other way round.

The cache is keyed by id only, whoever asks, so list only types whose entities are the same for every
caller (reference data, catalog entries). A one-to-many (`group_by`) loader is never cached, and
neither is a failure or a key the backend did not return.

### Built-in (default)

```yaml
shiguchi:
  graphql:
    data-loader:
      cache:
        Customer:
          ttl: 10m
          max-size: 100000
          refresh-after: 8m   # optional, shorter than ttl
        Region:
          ttl: 1h
```

Each type is an in-memory Caffeine cache per gateway instance. `refresh-after` keeps hot entities
fresh without a miss: a read of an entity older than that is still served the cached value, and the
stale ids found by one batch are reloaded in one background call, with the metadata (headers) of the
request that found them. An entity nobody reads simply expires at `ttl`. A failed refresh keeps the
cached value until `ttl` and counts as a failure, and so does an id the backend no longer returns.

A type under `cache` can be keyed by its GraphQL name (`ShopCustomer` once a rename or a
`graphql-type-prefix` applies), its proto full name, or a simple name that only one type carries
(`Customer`); the same spellings work in `DataLoaderCaches` (`put`, `evict`, `isCached`). A key
with dots needs Spring's bracket notation: `"[rel.Customer]":` in YAML, `cache[rel.Customer].ttl`
in a properties file.

### Spring's `CacheManager` (Caffeine, Redis, ...)

`cache-provider: SPRING` puts each listed type in the cache `shiguchi-<Type>` (`<Type>` is the
GraphQL name, whatever spelling the key uses) of the application's `CacheManager` instead, shared by every instance with the same `spring.application.name`. The
per-type `ttl` and `refresh-after` apply as on the built-in cache (each entry carries its own
lifetimes, and a stale read triggers the same background reload); `max-size` does not, since the
manager bounds the cache. The type still has to be listed under `cache`, with an empty entry if
nothing else: the list says which types are cached.
Adding a rename or a `graphql-type-prefix` changes the GraphQL name, so the type moves to a new
cache (`shiguchi-ShopCustomer` instead of `shiguchi-Customer`) that starts cold, and its metrics
follow the new name.

Caffeine through Spring, one spec for every cache:

```yaml
spring:
  cache:
    type: caffeine
    cache-names: shiguchi-Customer,shiguchi-Region
    caffeine:
      spec: maximumSize=100000,expireAfterWrite=2h,recordStats
shiguchi:
  graphql:
    data-loader:
      cache-provider: SPRING
      cache:
        Customer:
          ttl: 10m
        Region: {}   # ttl 1h, the default
```

Redis, shared by every gateway instance, so a key loaded by one is a hit on all of them:

```yaml
spring:
  cache:
    type: redis
    cache-names: shiguchi-Customer,shiguchi-Region
    redis:
      time-to-live: 10h         # at least 10 times the longest ttl, see below
      enable-statistics: true   # cache.gets / cache.puts meters
  data:
    redis:
      host: redis
shiguchi:
  graphql:
    data-loader:
      cache-provider: SPRING
      cache:
        Customer:
          ttl: 10m
        Region: {}   # ttl 1h, the default
```

Entries are stored as text (the envelope, Base64-encoded), so any serializer the manager uses (JDK
serialization by default for Redis, JSON, or plain strings) keeps them intact. With `@EnableCaching` and
`spring.cache.type` set, Spring Boot creates the manager. Startup fails under `SPRING` when there is
no unique `CacheManager`, and when the manager has no `shiguchi-<Type>` cache for a type listed
under `cache` and does not create caches on demand (list them in `cache-names`, or leave
`cache-names` out so the manager creates them). The check runs once the services' types are known,
so the cache name is the type's GraphQL name whichever spelling the `cache` key uses. A type that a
service brings in later (it was unreachable at startup, or a schema reload added it) cannot stop a
running gateway: its missing cache is logged as an `ERROR` and the type is loaded without a cache. A
`cache` key that names no type in the schema never fails startup, since schemas change at run time:
it is logged at `INFO` while services are still loading (one of them may bring the type) and as a
`WARN` once all have loaded.

### The application on Caffeine, Shiguchi on Redis

An application whose own `@Cacheable` methods use a local Caffeine manager can still share the
gateway's entity caches across instances: declare a second manager and name it with `cache-manager`.

```java
@Configuration
@EnableCaching
class Caches {
    @Bean
    @Primary
    CacheManager cacheManager() { // the application's @Cacheable methods
        CaffeineCacheManager m = new CaffeineCacheManager();
        m.setCaffeine(Caffeine.newBuilder().maximumSize(10_000).expireAfterWrite(Duration.ofMinutes(5)));
        return m;
    }

    @Bean
    CacheManager shiguchiCaches(RedisConnectionFactory redis) { // Shiguchi's entity caches
        return RedisCacheManager.builder(redis)
                .cacheDefaults(RedisCacheConfiguration.defaultCacheConfig().entryTtl(Duration.ofHours(10)))
                .enableStatistics()
                .build();
    }
}
```

```yaml
shiguchi:
  graphql:
    data-loader:
      cache-provider: SPRING
      cache-manager: shiguchiCaches
      cache:
        Customer: {}
```

A `cache-manager` name with no such bean fails startup.

### Schema reloads

A type's cached entities survive a schema reload while the type is still in the schema. When a
reload drops a type, or renames it (a new `(shiguchi.type).name` or `graphql-type-prefix`), the old
name's cache is released, but only once every configured service has loaded, since a service that
is still loading may bring the type back. On the built-in provider that drops the old cache's
entries and its `cache=shiguchi-<old name>` meters. Under `SPRING` the gateway stops using the old
`shiguchi-<old name>` cache; entries already in the shared store are not deleted and expire on the
cache's TTL. A type that returns later starts cold.

### Metrics

Each cached type reports the standard Micrometer cache meters, tagged `cache=shiguchi-<Type>`:
`cache.gets` (`result` = `hit`/`miss`), `cache.puts`, `cache.evictions`, `cache.size`. The built-in
provider binds them itself. Under `SPRING` they are bound through Spring Boot's
`CacheMetricsRegistrar` (Actuator) when the cache supports it: Caffeine needs `recordStats` in its
spec, Redis `enable-statistics`. Refreshes count in `shiguchi.graphql.dataloader.cache.refresh`,
tags `type` and `outcome` (`success`, `failure`), one per entity.

Hit ratio per type in Prometheus:

```promql
sum by (cache) (rate(cache_gets_total{cache=~"shiguchi-.*", result="hit"}[5m]))
  /
sum by (cache) (rate(cache_gets_total{cache=~"shiguchi-.*"}[5m]))
```

Refresh failures, which mean the cache is serving entities it could not reload:

```promql
sum by (type) (rate(shiguchi_graphql_dataloader_cache_refresh_total{outcome="failure"}[5m]))
```

### Writing to the cache

The `DataLoaderCaches` bean reads and writes the same per-type layer, under either provider. When
you learn of a change before the TTL would (a change stream, an admin action), put the new entity or
evict the old one:

```java
@KafkaListener(topics = "customer-updates")
void onCustomerUpdate(Customer updated) {
    caches.put("Customer", updated.getId(), updated); // a protobuf message, or a JSON-shaped map
}

void onCustomerDeleted(String id) {
    caches.evict("Customer", id); // the next load calls the backend
}
```

Every method returns `false` and does nothing for a type with no cache entry. Under `SPRING`,
`put` and `evict` also return `false` when the shared cache refused the write. The gateway then
falls back to something coarser rather than leave the old entity in place:

- a refused `put` writes a tombstone over the key, so the next load calls the backend;
- a refused `evict` (or a refused tombstone) moves the whole type to a new epoch. It applies on
  this instance at once, and is sent again every second until the cache takes it.

Entities are kept in the loader's shape, a map keyed by the JSON field names. `put(type, id,
Message)` writes what the gRPC loader would have mapped from the same message: 64-bit integers,
enums and well-known types come out exactly as a load gives them.

Under `SPRING`, for types loaded over gRPC, each entry also records the shape it was mapped in: a
fingerprint of the entity message's proto files and the service's configuration. Types loaded
over REST or by an application bean have no such fingerprint and always share entries. An instance whose loader maps the type
differently (a rolling deploy that changed the proto or the service config) reads the entry as a
miss and loads it again, instead of serving a field set it does not expect. Keys do not depend on
the shape, so an `evict` from any version removes the entry for all of them. During the rollout two
versions overwrite each other's entries, which costs misses, never wrong data.

See [Keeping enriched data fresh](enrichment.md#keeping-enriched-data-fresh).

### Why the gateway's other caches stay in memory

Only the entity caches and the two response caches can move to a `CacheManager`. The document cache and persisted queries hold
parsed graphql-java documents, which do not serialize. The schema, descriptors, routes and
rate-limit buckets are per-instance state rebuilt from configuration. They are read on every request,
where a network round trip to Redis would cost more than the work they save. Entities are different:
they are plain JSON values, each one stands for a backend call, and sharing them across instances
multiplies the hits. Responses are the same: bytes that stand for a whole request.

## Where the caches live

Three caches take a provider: the REST response cache (`rest.response-cache.provider`), the GraphQL
response cache (`graphql.response-cache.provider`) and the DataLoader cache
(`graphql.data-loader.cache-provider`, see [above](#graphql-dataloader-cache)).
`SHIGUCHI`, the default, keeps entries in memory on each instance. `SPRING` keeps them in a cache of
the application's Spring `CacheManager`, typically Redis, shared by every instance on it:

```yaml
shiguchi:
  rest:
    response-cache:
      enabled: true
      provider: SPRING
      cache-manager: shiguchiCaches   # optional: a CacheManager bean name; default the unique one
      cache-name: shiguchi-rest-responses
  graphql:
    response-cache:
      enabled: true
      provider: SPRING
      cache-name: shiguchi-graphql-responses
```

What stays the same under `SPRING`: the key, the route TTLs, `stale-while-revalidate`,
`max-entry-size`, what is stored and when, `Cache-Status`, and that a cache failure never fails a
request (a read that errors or takes over 250 ms is a miss, a write that fails is dropped, and both
count in `shiguchi.cache.store.errors`, tags `cache` and `op`). What changes: `max-size` and
`max-entries` do not apply (the manager bounds the cache; a non-default value logs a warning), and
invalidation works by epochs instead of removing entries.

**Redis Cluster.** The `SPRING` caches only use the `Cache` operations of Spring's API and run no
scripts, so any Redis the `CacheManager` can reach works, Cluster included. The
[enrichment view](enrichment.md)'s `RedisDependencyIndex` is different: each root's replace and
remove is a Lua script that also updates the reverse-dependency keys (`:rev:<entity>`) of the
entities it reads from the index at run time, so it cannot declare those keys up front. Every key of
one plan's index shares the `{<fingerprint>}` hash tag, so all of them are in one slot, which Redis
Cluster accepts. A Redis-compatible server or proxy that rejects a script touching a key it did not
declare is not supported for the dependency index.

**Entries carry their own lifetimes.** Each value is stored in an envelope with the time it was
written, the end of its TTL and of its stale window, and the epochs current when it was looked up. A
read past the stale window is a miss whatever the cache's own TTL. The cache's TTL only bounds
memory, and the epoch keys live in the same cache, so set it to **at least 10 times the longest TTL
plus stale window** of anything stored there. If a service or global epoch key expires early, every
entry under it becomes a miss. That is safe, but in effect it empties the cache.

**The cache needs an entry TTL.** Two kinds of epoch are unbounded: per-path epochs (REST) and
per-type epochs (DataLoader). Their keys are created only when something invalidates them, never on
a read, and a missing one counts as the initial epoch. Only the cache's TTL removes them. A bump is
written after the entries it invalidates, so with a TTL the epoch key always outlives them. The
gateway warns at startup when the cache has no entry TTL.

The same reasoning rules out letting the store evict keys on its own. Suppose Redis, at `maxmemory`
with an evicting policy (`allkeys-*`, or `volatile-*` since every key has a TTL), drops a per-path or
per-type epoch key before the entries it invalidated. That epoch reads as initial again, and entries
written before the bump can be served again until their own TTL ends. Size Redis so it does not
reach `maxmemory`, or give the gateway a Redis of its own.

**Invalidation by epochs.** A write to a REST path, a GraphQL mutation, `DELETE
/actuator/gateway-cache`, and `DataLoaderCaches.evictAll` move an epoch to a new random value: the path (REST),
the service, the type, or everything. Entries written under the old value never match
again and age out on the cache's TTL; nothing scans or clears the cache, so a shared Redis keeps
whatever else lives in it. For the response caches a schema reload changes the schema fingerprint that is part of
every key, with the same effect; entities outlive reloads, as on the built-in cache. Each instance reads the epochs at most once a second, so **another instance
can serve an invalidated entry for up to one second**. The instance that made the write sees it at
once.

**Invalidations the cache refuses.** When Redis refuses or times out a bump, the instance keeps it
pending, uses it locally, and sends it again every second until it lands. After five failures in a
row, the instance stops sending anything to the cache for five seconds, then sends a single probe.
For the REST response cache the queue is bounded. Past 1 000 pending bumps the gateway stops queuing
them and moves the global epoch instead, which makes every entry in that cache a miss. Each such
collapse counts in `shiguchi.cache.store.errors` with `op=collapse`.

**Writes from an instance that has not read the epochs.** An entry carries the epochs current when
it was written. A write on an instance that never read one of them behaves in one of two ways:

- If the epoch is per-path or per-type, the write stamps the initial epoch. That is what a missing
  key means on every instance.
- If it is any other epoch, the write is dropped and counts with `op=drop`.

**Ordering across instances is best effort.** Writes go to the cache in the order each instance makes
them, without waiting for an answer. Two instances that store the same key at the same time leave
whichever write the cache applied last; an evict leaves a short-lived tombstone so a load already in
flight elsewhere does not bring the entity back. A compare-and-set write is not used. If a read on
another instance right after a write matters, configure the Redis cache writer with
`immediateWrites(true)` (Spring Data Redis otherwise acknowledges a `put` before Redis has it):

```java
RedisCacheManager.builder(RedisCacheWriter.create(redis, writer -> writer.immediateWrites(true)))
```

**Namespaces.** Keys start with `shiguchi:<spring.application.name>:<cache>`, so two applications
pointed at one Redis never read each other's entries. Instances of one application must share the
name, or they share nothing. Without `spring.application.name` the namespace is `default`, shared
with every other unnamed application on the same Redis, and the gateway logs a warning at startup.

**What reaches the cache.** Keys are SHA-256 hashes of everything in the key: the caller's
`Authorization` value, the principal and the path never reach Redis in clear. For values with little
entropy (an email, a numeric id) a hash only obscures them: anyone holding the keys can test guesses.
Bodies and entities are stored as served, in clear. Encrypt the connection (`spring.data.redis.ssl`)
and the volume if they are sensitive.

**The cache is inside the trust boundary.** Whoever can write to it can make the gateway serve any
response or entity to any caller. Give Redis the same protection as the gateway itself: its own
credentials, no access from clients, and no other application writing to the same keys.

**Per-tenant answers.** A shared cache makes a missing key part costly: when an answer depends on a
request header the key does not contain (a tenant header, say), list it in `vary-headers`
(GraphQL). REST keys already include every forwarded header and the caller unless the rule is
`PUBLIC`.
