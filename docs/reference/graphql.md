# GraphQL reference

The GraphQL schema is generated from the same proto descriptors as the REST routes, shaped by the
`(shiguchi.graphql)`, `(shiguchi.field)`, `(shiguchi.type)` and `(shiguchi.method)` options. Option
fields are listed in [proto-options.md](proto-options.md); config keys in
[configuration.md](configuration.md).

## 1. Schema mapping

### Scalars and composites

| Proto | GraphQL |
| --- | --- |
| `string`, `bytes` | `String` |
| `int32`, `sint32`, `uint32`, `fixed32`, `sfixed32` | `Int` |
| `int64`, `sint64`, `uint64`, `fixed64`, `sfixed64` | `String` |
| `float`, `double` | `Float` |
| `bool` | `Boolean` |
| enum | `enum <SimpleName>` with the proto value names |
| message | `type <SimpleName>` (output), `<SimpleName>Input` (input) |
| `repeated T` | `[T!]` |
| `oneof` | fields emitted flat, no union; arguments giving values to two members of one `oneof` are refused |
| `map<K,V>` | no map-specific handling; appears as repeated `<Name>Entry` message |

Types are named by simple name (package dropped), so two messages with the same simple name in
different packages collide. Message nesting is capped at depth 10.

### Well-known and mapped types

| Proto type | GraphQL |
| --- | --- |
| `google.protobuf.Any`, `Struct`, `Value` | `JSON` |
| `google.protobuf.ListValue` | `[JSON]` |
| `google.protobuf.Timestamp` | `DateTime` |
| `google.protobuf.Empty` | `Void` |
| `Duration`, `FieldMask`, wrapper types | `String` |
| `google.type.Date` | `LocalDate` |
| `google.type.TimeOfDay` | `LocalTime` |
| `google.type.Decimal` | `Decimal` |
| `google.type.DateTime` | `String` |
| `google.type.Money` | `JSON` |
| type with a custom `ProtoScalarCodec` | its `graphQlName`, else chosen by shape |

`LocalDate`, `LocalTime` and `Decimal` are declared only when `shiguchi.json.scalar-types` enables
them. `JSON`, `DateTime` and `Void` are always declared.

### Type names

An object, input or enum type is named after the proto message or enum's simple name (input types get
`Input`). Resolution, first match wins: `(shiguchi.type).name` / `(shiguchi.enum_type).name`, then the
service's `graphql-type-prefix` + simple name, then the simple name. Well-known types
(`google.protobuf.*`, `google.api.*`) are never renamed or prefixed. Two different proto types that
end up with the same name are a collision: a `WARN` names both full names and both services, and the
second is merged into the first, or the build fails with `shiguchi.graphql.fail-on-type-collision`.
A type reached by services with different prefixes takes the prefix of the first in
`shiguchi.services` order, with a `WARN`.

Configuration that names a type (`relationships[]` `from`/`to`, `data-loader.types.*`,
`data-loader.cache.*`, `loader_for`, `resolves_type`, `parent_type`) accepts the GraphQL name
(`BetaItem`) or the proto full name (`beta.v1.Item`); a simple name carried by only one type also works.

### Operation type and field name

| Case | Result |
| --- | --- |
| `(shiguchi.graphql).name` set | field name = `name`; `type` selects QUERY (default), MUTATION, SUBSCRIPTION or RESOLVER |
| no `name` | convention: service name without `Service` suffix, first letter lowercased, plus method name capitalised (`bookGetBook`) |
| convention op type | MUTATION if the method name starts with `create`, `update`, `delete` or `upsert` (case-insensitive), else QUERY |
| per-service GraphQL disabled | the service's methods are not exposed |

### Return types

| Case | Return type |
| --- | --- |
| server-streaming RPC that is not a SUBSCRIPTION | `[T!]` |
| SUBSCRIPTION | one item per event |
| response `pluck` | the plucked field's type (list if repeated) |
| response with a repeated message field and `page_info` | Relay `<X>Connection`; shared `PageInfo` type |
| no queries in the schema | `_placeholder: Boolean` on `Query` |
| response message with no fields (`message UnlinkResponse {}`) | object type with one nullable `_placeholder: Boolean`; select `{ _placeholder }` (resolves to `null`) or `{ __typename }` |
| `google.protobuf.Empty` | the `Void` scalar, no placeholder |

The placeholder exists because GraphQL forbids object and input types without fields. It is added only
to a message that declares no fields at all, so a real field cannot collide with it. A route of type
RESOLVER that adds fields to such a type replaces the placeholder. A message whose fields are all
omitted by configuration (`omit`, filtered names) is not covered and stays field-less.

### Arguments

| Case | Result |
| --- | --- |
| `page_request`, `sort_fields`, `read_mask` request fields | removed from user args; pagination args are injected instead |
| `arg_fields` set (entries may be comma separated) | only those request fields become top-level args |
| MUTATION | `input: <Request>Input!` (when the request has user fields) |
| QUERY, all fields scalar, at most 5 | one argument per field |
| QUERY otherwise | `input: <Request>Input` (nullable) |
| request with no fields | no arguments |
| nested message with no fields | `<Message>Input` with one optional `_placeholder: Boolean`; accepted and dropped before the proto message is built |

Injected arguments: `first: Int, after: String` when the request has `page_request`, and
`sort: [SortFieldInput]` when it has `sort_fields`. The shared types are `input SortFieldInput { field:
String!, sortOrder: SortOrder }` and `enum SortOrder { SORT_ORDER_UNSPECIFIED SORT_ORDER_ASC
SORT_ORDER_DESC }`.

A request without `page_request` can declare its own paging fields (`page_size`, `page_token`). They
are ordinary arguments and reach the backend unchanged, on REST as well, except that a negative
page size is still rejected. The same holds for a request's
own `sort` field when it has no `sort_fields`.

Field-level options on input fields: `default` emits `= value`, `required` adds `!`, `id` forces
`ID`, `omit` hides, `name` renames. YAML `fieldOverrides` (`TypeName.protoFieldName`) win over
proto annotations per field.

## 2. Annotation options

Full field lists: [proto-options.md](proto-options.md).

| Option | Effect on the GraphQL surface |
| --- | --- |
| `(shiguchi.graphql)` `name`, `type` | root field name and operation type |
| `description`, `deprecation_reason` | field docstring, `@deprecated(reason:)`; description falls back to the proto comment |
| `parent_type` | attaches the field to another type (RESOLVER) |
| `arg_fields` | restricts and flattens arguments |
| `pluck` | returns a nested field of the response |
| `loader_for`, `loader_ids_field`, `loader_result_field` | DataLoader batching; ids field is inferred when empty |
| `cost` | weight of the field in the cost calculation (see 4) |
| `directives` | raw directives appended to the root field |
| `live`, `invalidated_by` | live query behaviour (see 6) |
| `(shiguchi.field)` `required`, `id`, `omit`, `name`, `default` | input field shape |
| `resolves_type` | adds a companion resolver field returning that type |
| `batch_key` | DataLoader key; also federation key fallback |
| `cost` | recorded as `Type.field` weight |
| `shareable`, `external`, `requires`, `provides` | federation directives (only with federation on) |
| `directives` | raw directives appended to the field |
| `(shiguchi.type)` `keys`, `unresolvable` | federation keys; `unresolvable` emits `resolvable: false` |
| `(shiguchi.type)` `description`, `directives` | type docstring, raw directives |
| `(shiguchi.type)` `name` | GraphQL name of the object type (input: `<name>Input`); no prefix added |
| `(shiguchi.enum_type)` `name` | GraphQL name of the enum type; no prefix added |
| `(shiguchi.method)` `cache_ttl_seconds` | makes the method cacheable by the response cache |
| `(shiguchi.method)` `auth_scopes` | forces per-caller cache keys |

With federation off, federation options log a warning once and are ignored. `requires` and
`provides` are validated as selection sets at build time.

## 3. Error extensions

Selected by `shiguchi.graphql.error-format` (`NATIVE` default since 0.21, `GRPC`). Applies to
`GrpcBackendException` or `StatusRuntimeException` found in the cause chain; other exceptions go to
the default DGS handler. The message is the status description, else the status code name.

| Key | GRPC | NATIVE | Value |
| --- | --- | --- | --- |
| `grpcCode` | yes | yes | gRPC status code name |
| `errorType` | yes | yes | see mapping below |
| `service`, `method` | yes | yes | when known |
| `code` | no | yes | see mapping below |
| `details` | yes (proto3 JSON with `@type`, if non-empty) | non-BadRequest details only | |
| `fieldErrors` | no | yes, for a `BadRequest` | `[{field, message, rule?}]` |

Failures of a relationship (DataLoader) batch use the same shape, with these extra keys:

| Key | When | Value |
| --- | --- | --- |
| `httpStatus`, `type`, `endpoint` | the loader is a REST (OpenAPI) one | upstream HTTP status (when there was a response), failure type, the endpoint called; `grpcCode` is derived from them |
| `omittedFailures`, `loadedType` | more than 20 keys of one loader failed in a request | the count of failures not listed and the loaded GraphQL type; the message gets the suffix `(and N more <Type> loads failed; not listed)` |

The cap is applied per batch: once a loader has 20 listed errors in a request, each later batch of that loader adds one summary error that counts only that batch's omitted keys. The fields of the omitted keys resolve to null. `data-loader.on-error: "NULL"` turns these errors off.

`fieldErrors[].field` is the GraphQL argument path: snake_case becomes camelCase, prefixed with
`input.` when the field has an `input` argument and the path does not start with a declared
argument. `rule` is the violation reason and is omitted when empty.

NATIVE example:

```json
{"message": "name is required", "path": ["createBook"],
 "extensions": {"code": "BAD_USER_INPUT", "grpcCode": "INVALID_ARGUMENT", "errorType": "BAD_REQUEST",
   "service": "bookstore.BookService", "method": "CreateBook",
   "fieldErrors": [{"field": "input.name", "message": "must not be empty", "rule": "required"}]}}
```

GRPC example:

```json
{"message": "name is required", "path": ["createBook"],
 "extensions": {"grpcCode": "INVALID_ARGUMENT", "errorType": "BAD_REQUEST",
   "service": "bookstore.BookService", "method": "CreateBook",
   "details": [{"@type": "type.googleapis.com/google.rpc.BadRequest"}]}}
```

The examples are illustrative. Each `details` entry is the detail message as proto3 JSON with its
`@type`; only the `@type` is shown above. The error is a DGS `TypedGraphQLError`, so DGS also adds
its own `classification` key to `extensions`.

| gRPC status | `code` (NATIVE) | `errorType` |
| --- | --- | --- |
| INVALID_ARGUMENT, OUT_OF_RANGE | `BAD_USER_INPUT` | `BAD_REQUEST` |
| FAILED_PRECONDITION, ALREADY_EXISTS, ABORTED | `BAD_USER_INPUT` | `FAILED_PRECONDITION` |
| UNAUTHENTICATED | `UNAUTHENTICATED` | `UNAUTHENTICATED` |
| PERMISSION_DENIED | `FORBIDDEN` | `PERMISSION_DENIED` |
| NOT_FOUND | `NOT_FOUND` | `NOT_FOUND` |
| UNAVAILABLE, DEADLINE_EXCEEDED, RESOURCE_EXHAUSTED, CANCELLED | `SERVICE_UNAVAILABLE` | `UNAVAILABLE` |
| UNKNOWN | `INTERNAL_SERVER_ERROR` | `UNKNOWN` |
| any other | `INTERNAL_SERVER_ERROR` | `INTERNAL` |

Under `NATIVE`, the errors graphql-java raises before any backend call (a syntax error or a failed
validation, such as an unknown field; an introspection query refused by `shiguchi.graphql.introspection`;
and a query refused by `limits.max-depth` or `limits.max-complexity`) carry `code: BAD_USER_INPUT` as well. Under `GRPC` they stay
as graphql-java produces them.

## 4. Limits

All off by default. Keys under `shiguchi.graphql.limits`.

| Limit | Key | Behaviour |
| --- | --- | --- |
| Depth | `max-depth` | graphql-java `MaxQueryDepthInstrumentation`; `0` = off; the error message contains `maximum query depth exceeded` |
| Complexity | `max-complexity` | refused with `maximum query complexity exceeded <cost> > <max>` (ValidationError) |
| Stream items | `max-stream-items` | a server-streaming query yielding more items fails the field (`stream exceeded the maximum of <max> items`) and cancels the upstream; `0` = off; subscriptions not capped |
| Cost budget | `budget.per-minute` | token bucket per caller; see below |
| List size | `default-list-size` | multiplier for list fields without a `first` argument; minimum 1 |
| Cost report | `report-cost` | puts `extensions.cost` on the response |

Cost of a field is `(weight + childCost) * multiplier`, so nested lists multiply. Weight comes from
the `cost` option (default 1). The multiplier is 1 for a field that is not a list; for list-typed
fields (including non-null lists) it is the field's own `first` argument if greater than 0, else the
parent field's `first` when the parent is not itself a list, else `default-list-size`. The total is
capped at `Integer.MAX_VALUE`. The cost is also in the GraphQL context under
`shiguchi.graphql.cost`.

Budget: the bucket has capacity `per-minute` and refills at `per-minute / 60` tokens per second.
An operation is charged `max(1, min(cost, per-minute))`. The caller key follows
`shiguchi.rate-limit.key` (`IP`, `PRINCIPAL`, `PRINCIPAL_OR_IP`; default `PRINCIPAL_OR_IP`) and
`client-ip-header` and `trusted-proxies`; a request with no key is not charged. State is in memory, or Redis when
`shiguchi.rate-limit.backend=REDIS`. On exhaustion the error message is
`query cost budget exhausted: retry in <n> s`, classification `RATE_LIMITED`, with
`extensions.retryAfter` and a `Retry-After` header. The HTTP status stays 200.

In-process operations (`ExecutionGraphQlService.execute` with a request that is not a
`WebGraphQlRequest`) get the same limits. `max-depth` is an instrumentation and applies as is;
complexity, budget and `report-cost` are applied by the service wrapper, before execution. The budget
key is the authenticated principal only: an anonymous caller, or any caller under key `IP`, is not
charged. A budget refusal has `extensions.retryAfter` and no header. Web operations are priced and
charged once, by the interceptor.

## 5. Response cache

`shiguchi.graphql.response-cache.enabled`. `provider: SHIGUCHI` (default): per-instance Caffeine
cache bounded by `max-entries` and `max-size`, entries dropped past their TTL and stale window, no
cross-instance invalidation, emptied on schema reload. `provider: SPRING`:
the cache `cache-name` (`shiguchi-graphql-responses`) of a Spring `CacheManager` (`cache-manager`,
default the unique one), shared by every instance; a mutation moves the epochs of its services, every
storage key carries the schema fingerprint, and another instance can serve an invalidated entry for
up to about one second. See [caching.md](../guides/caching.md#where-the-caches-live).

| Aspect | Rule |
| --- | --- |
| Cached | queries whose every root field's method has `cache_ttl_seconds > 0`; TTL = minimum |
| Not cached | unknown root field, root-level fragments (opaque), subscriptions, WebSocket, requests accepting `multipart/mixed`, responses with errors, responses whose approximate JSON size exceeds `max-entry-size`; multi-operation documents need `operationName` |
| Key | SHA-256 of document, operationName, canonical variables, caller part, the values of the `vary-headers` |
| Caller part | principal name (or `anonymous`) and a hash of its sorted granted authorities, when `vary-by-principal` is true, any root method or batch loader route has `auth_scopes` or authz rules, or a custom `GatewayAuthorizer` or a `GatewayPolicy` is active; else empty |
| Mutations | always run, then evict entries built from the services behind their root fields; opaque root evicts all |
| Stale | within `stale-while-revalidate` past TTL the entry is served and one background refresh runs |
| Concurrent misses | requests with the same key share one execution per instance; a response with errors or a failure is not shared, and the waiting requests run the query themselves; cancelled only when every caller has cancelled |

| Header | Value |
| --- | --- |
| `Cache-Status` | `shiguchi; hit`, `shiguchi; hit; detail=stale`, `shiguchi; fwd=miss; stored`, `shiguchi; fwd=miss`, `shiguchi; fwd=miss; collapsed` |
| `Age` | seconds, on a hit |

Metric: counter `shiguchi.graphql.response.cache`, tag `result=hit|stale|miss|coalesced`.

## 6. Features

### Incremental delivery (`@defer`, `@stream`)

`shiguchi.graphql.incremental.enabled`. Declares `directive @defer(if: Boolean! = true, label: String)
on FRAGMENT_SPREAD | INLINE_FRAGMENT`. A POST to the GraphQL path with `Accept: multipart/mixed` and a
JSON object body is answered as `multipart/mixed; boundary="-"; deferSpec=20220824`: the initial
`{data, hasNext}` part, then `{incremental: [{path, label, data}], hasNext}` parts. When nothing was
deferred the answer is plain JSON. A client that does not accept `multipart/mixed` gets the complete
JSON result. Not applied to cached responses, batches or WebSocket. Request bodies over 256 KiB get
413. `@stream` is not supported by the engine.

### Live queries (`@live`)

`shiguchi.graphql.live.*`. Declares `directive @live(throttleMs: Int) on QUERY`. The operation runs,
then again when a mutation through this gateway touches a service behind its root fields, sending
each full result. WebSocket (`graphql-transport-ws`) and SSE only; invalidation reaches this instance
only.

| Key | Meaning |
| --- | --- |
| `min-interval` | least time between runs; a larger `throttleMs` hint is kept |
| `max-per-principal` | concurrent live queries per principal; next is refused with `LIVE_LIMIT` |
| `max-total` | concurrent live queries on this instance |
| `refresh-interval` | rerun after this long without news; zero = never |
| `max-concurrent-reexecutions` | reruns in flight; the rest queue in order |

`invalidated_by` (on `(shiguchi.graphql)`, `repeated string`) names Cursus topics whose events re-run the
live queries selecting that method. Topics must be exact (`namespace:name`); a wildcard entry is skipped
with a warning. It needs the push module (`shiguchi.cursus.enabled`). The routes are re-read every 30 s,
and each instance reacts to the event itself (the result is not relayed).

### Subscriptions

Methods with `(shiguchi.graphql).type = SUBSCRIPTION` emit one item per stream message. They are served
over WebSocket (`graphql-transport-ws`) only when `spring.graphql.websocket.path` is set (the end-to-end
test uses `/graphql/ws`); there is no default path. `GraphQlContributor` beans (the push module) can add
Subscription fields and types. When the `graphql` surface requires authentication the upgrade itself is
open and the socket is gated: send `{"Authorization": "Bearer <jwt>"}` in `connection_init`, or operations
are refused as `unauthenticated`. The validated `connection_init` bearer is also sent to the backend as
`authorization`, like an HTTP request's own header, unless an `UpstreamCredentialSource` bean (the BFF, a
token exchange) supplies the upstream credential.

### Relationships

Relationship fields (`Order.customer`, `Customer.orders`) are declared by proto annotation, OpenAPI
`x-shiguchi-*` extension, YAML or bean, and resolved through DataLoaders, so one operation makes one
batched call per loader. The sources and their precedence are in
[Which way should I declare it?](../guides/graphql-annotations.md#which-way-should-i-declare-it), and
`GET /actuator/gateway-relationships` reports what was resolved
([observability](../operations/observability.md#the-gateway-relationships-endpoint)).

### Batching

`shiguchi.graphql.batch.max-operations` (0 = off). A POST whose JSON body is an array runs each
element through the full interceptor chain in order, and answers with an array of results in the same
order. Limits, introspection and the cost budget apply per operation; the batch is charged the sum.
Each operation has its own DataLoader registry, so relationship loads batch within one operation and
never across the array: N operations that each select `authors { books { title } }` make N loader calls,
not one. Keep array operations for independent queries and write a single query for a list with
nested relationships. Each operation is costed on its own (a one-to-many list field under a list
multiplies by the parent list's size) and the batch is charged the sum. A batch over the maximum, an empty batch, invalid
JSON or a non-object element gets 400; a body over 256 KiB times the maximum gets 413. `Retry-After`
is the largest among the results.

### Federation

`shiguchi.graphql.federation.enabled`. Declares scalars `_Any` and `_FieldSet`; directives `@key`,
`@external`, `@requires`, `@provides`, `@extends`, `@shareable`; `Query._service: _Service!`
(`type _Service { sdl: String! }`); `Query._entities(representations: [_Any!]!): [_Entity]!`; and
`union _Entity` over keyed types. Keys come from `(shiguchi.type).keys`, else the field with
`batch_key`. `_entities` resolves by the first single-field key; composite keys are published only.
The entity name is the GraphQL type name, so `(shiguchi.type).name` or a `graphql-type-prefix` changes
the `__typename` other subgraphs and the router use for it.
The federation types and fields (`_Any`, `_Service`, `_Entity`, `_service`, `_entities`) are added by the
Apollo federation transformer that DGS applies; the gateway supplies the `_entities` fetcher and the
`__typename` resolution. `_service { sdl }` returns the subgraph SDL without the federation directives,
as that transformer prints it. Needs at least one keyed type.

### Enrichment without a query

`Enricher` (bean, EXPERIMENTAL) joins relationships onto a batch of messages you already hold (a Kafka
poll, a batch job) through the same loaders, chunking and per-type cache as the schema, with no query
parsed or executed. It works in an application with no web server (`spring.main.web-application-type:
none`). See the [enrichment guide](../guides/enrichment.md).

| Type | Role |
| --- | --- |
| `Enricher` | `plan(type)`, `fromSelection(type, "{ ... }")`, `enrich(plan, items[, metadata])` returning `Mono<EnrichResult>` |
| `GraphQlSchemaReadiness` | bean whenever GraphQL is on, with or without a web server: `ready()` (`Mono<Void>`, completes once every service under `shiguchi.services`, and with discovery auto-registration every service the first registry sync routes, has loaded and the schema has been rebuilt with it; never errors), `await(timeout)` (blocks; `IllegalStateException` naming the pending services on timeout), `isReady()`, `pending()`. `pending()` names `discovery (first registry sync)` until that sync has run. Latched once ready; ready at once with nothing to wait for. See [Waiting for the schema](../guides/enrichment.md#waiting-for-the-schema) |
| `EnrichmentPlan` | immutable plan: `select`, `selectAll`, `join`, `joinWith`, `onMissingKey(SKIP\|FAIL)`, `maxBatch`, `trackDependencies` |
| `EnrichResult` | `items()` in input order, `failures()` by input index, `dependencies()` by input index (`EntityRef` set) |
| `EnrichmentException` | one failure: join `path()`, `key()`, cause |
| `DataLoaderCaches` | `put`, `evict`, `evictAll`, `isCached` on the per-type entity caches (both providers); `put` and `evict` return false when the type is not cached or the cache already refused the write; `putAsync`, `evictAsync`, `evictAllAsync` return `Mono<Boolean>`, completing once the write is handed to the cache. `put(type, id, Message)` maps the message as the gRPC loader does. Under `SPRING` each entry carries the shape its loader maps the type in; an entry in another shape is a miss |
| `EnrichmentView` | `builder(enricher, plan)`, then `build()`; `output()` (`Flux<Enriched>`), `overflow()` (`Flux<Overflow>`), `reenrichAll()` (`Mono<Long>`, the roots queued), `reenrichFrom(fingerprint)` (`Mono<Long>`, the roots re-enriched: needs `output()` subscribed, goes a page at a time, and fails, keeping the old entries, when any root came out failed), `fingerprint()`, static `fingerprint(plan)` |
| `EnrichmentView.Builder` | see the options below |
| `EnrichmentView.Overflow` | `ref()` (`EntityRef`), `dependents()`: an entity change past `maxFanOut` |
| `Change` | `upsert(id, entity[, version])`, `delete(id[, version])`; `id()`, `entity()`, `version()` (`Long`, null when unversioned), `deleted()` |
| `Enriched` | `of(rootId, item, version, failures)`, `deleted(rootId, version)` (a tombstone, version null when unknown), `failed(rootId, failures)` (a root the view gave up on; non-empty failures); `rootId()`, `item()` (null on a tombstone or failure), `version()`, `failures()` (`List<EnrichmentException>`), `deleted()`, `failed()`, `ok()` |
| `EntityRef` | what an item was built from, by `kind()`, `name()`, `id()`: `entity(type, id)` (`ENTITY`: GraphQL type and entity id, also a one-to-many child by its batch key), `group(loaderName, parentKey)` (`GROUP`: the children of a one-to-many loader such as `Book#by:authorId` under one parent), `custom(joinName, key)` (`CUSTOM`: a `joinWith` key), `of(kind, name, id)` |
| `DependencyIndex` | SPI, per plan fingerprint: `replaceAll(fp, List<Replace>)` (each `Replace.of(rootId, version, dependencies, revive)` atomic on its own, one `Boolean` per write, false when a newer version or a tombstone rejected it), `remove(fp, rootId, version)` (leaves a tombstone), `dependentCount(fp, ref)`, `dependents(fp, ref, cursor, limit)`, `rootIds(fp, cursor, limit)` (pages by root id, `Page.of(ids, next)`, `Page.empty()`), `drop(fp)`, `registerFingerprint(viewName, fp)` (atomic; returns the view's earlier fingerprints not yet retired, oldest first, so the plans to migrate from; empty when a newer plan is registered), `retireFingerprint(viewName, fp)` (after a completed migration). `Page` and `Replace` are final classes |
| `InMemoryDependencyIndex` | default; `new InMemoryDependencyIndex()` or `(tombstoneTtl)`, tombstones kept 24 h by default (`DEFAULT_TOMBSTONE_TTL`) |
| `RedisDependencyIndex` | package `dev.appiaworks.shiguchi.graphql.redis`; `(redis)`, `(redis, prefix)`, `(redis, prefix, tombstoneTtl)` on a `ReactiveStringRedisTemplate`; prefix `shiguchi:enrich`, tombstones 24 h by default; each replace or remove is one version-conditional Lua script; one plan's keys share a hash tag (one Cluster slot); the replace and remove scripts also touch undeclared `:rev:<entity>` keys under that tag, so a server or proxy that only allows declared keys is not supported |
| `RootStore` | the roots kept for refetching when no loader serves the root type: `put(rootId, root, version)` (`Boolean`, false with nothing changed when the stored copy is newer), `putAll(roots, versions)` (the ids written), `get(rootIds)`, `remove(rootId)`, `asLoader()`; `InMemoryRootStore`, `RedisRootStore(redis, name)` (package `dev.appiaworks.shiguchi.graphql.redis`) or `(redis, prefix, name)` (one `name` per view) |

`EnrichmentView.Builder` options:

| Option | Default | Meaning |
| --- | --- | --- |
| `roots(flux)` | empty | new or changed roots: protobuf messages or JSON-shaped maps carrying `idField` |
| `rootChanges(Flux<Change>)` | empty | the roots as versioned changes: an upsert enriches (its version is the output's when the root has no `versionField`), a delete removes at its version |
| `rootDeletes(Flux<String>)` | empty | ids of deleted roots: each forgets its index entries and emits `Enriched.deleted` |
| `changes(type, Flux<Change>)` | — | changes of the entities of one GraphQL type (`ENTITY`); call once per type |
| `changes(kind, name, Flux<Change>)` | — | changes of a `GROUP` (loader name; the change id is the parent key) or `CUSTOM` (join name) ref |
| `name(name)` | unset | registers the plan fingerprint under this name in the index; a changed fingerprint re-enriches the previous plan's roots, then drops and retires its entries. An interrupted migration resumes on the next start; an instance still on an older plan never migrates back |
| `rootLoader(loader)` / `rootStore(store)` | the `Enricher`'s loader for the root type | how roots are refetched; `build()` fails with none of the three |
| `index(index)` | `InMemoryDependencyIndex` | where the dependencies live |
| `caches(caches)` | none | `DataLoaderCaches` entity changes write through to, and roots are put in when their type is cached |
| `versionField(type, field)` | none | the type's version field by JSON or proto name; `build()` fails on a type the plan does not reach or a field it lacks |
| `idField(field)` | `id` | the root's id field |
| `coalesce(duration)` | 1 s | how long roots and changes are gathered into one batch |
| `pageSize(n)` | 500 | most roots enriched, refetched or paged in one go |
| `partitions(n)` | 16 | lanes processing roots concurrently; one root always on the same lane, in order |
| `maxFanOut(n)` | 100 000 | most roots one change re-enriches before it becomes an `Overflow` |
| `overflowBuffer(n)` | 1024 | overflows held for a slow `overflow()` subscriber before being dropped |
| `reenrichPerSecond(n)` | 1 000 | pace of `reenrichAll()` and `reenrichFrom` |
| `retry(maxRetries, minBackoff)` | 3, 100 ms | exponential retry of a failing batch, and of a root whose joins failed transiently; then root by root, a root still failing is `Enriched.failed` with its index entry untouched (never a partial document). `0` goes straight to root by root |
| `retryOn(predicate)` | gRPC `UNAVAILABLE`, `DEADLINE_EXCEEDED`, `RESOURCE_EXHAUSTED`, `ABORTED`; any non-gRPC error but `IllegalArgumentException`, `IllegalStateException`, `NullPointerException`, `ClassCastException` | which errors are transient, so retried (an `EnrichmentException` is judged by its cause); a root with only non-transient failures comes out enriched with its `failures()` |
| `metadata(metadata)` | empty | the gRPC metadata every load carries (no caller: route authorization and per-caller credentials do not apply) |
| `protoJson(protoJson)` | `ProtoJson.defaults()` | how protobuf roots and changes become maps; pass the gateway's |
| `meterRegistry(registry)` | none | where the view's meters register |
| `fingerprint(fp)` | `fingerprint(plan)` | overrides the plan fingerprint |

The output never terminates on a bad root or a backend outage, and never completes, even when the
input streams do: cancel it to stop the view, never `blockLast()` it. A root a change re-enriches that
the root loader no longer finds comes out as `Enriched.deleted`. A root copy (`RootStore`) is written
only when its version is newer than the stored one. A change's dependents are paged and streamed,
each page read retried on its own. An id-list join with any failed id
resolves to `null` (the failure is listed), never a partial list; an item with no list joins `[]`,
also under `onMissingKey(FAIL)`. The GraphQL endpoint does the same under `on-error: NULL`.

Meters: Caffeine cache metrics per cached type (`cache.gets`, `cache.puts`, `cache.evictions`, ... with
`cache=shiguchi-<TypeName>`), the same through Boot's `CacheMetricsRegistrar` under `SPRING`,
`shiguchi.graphql.dataloader.cache.refresh` (tags `type`, `outcome` = `success`/`failure`/`not_found`) per
refreshed entity, and `shiguchi.cache.store.errors` (tags `cache`, `op`) for failed reads and writes of a
`SPRING` cache, which become misses and no-ops. `op` is `get`, `put` or `decode` (an entry that does
not read back); `breaker`, a call skipped while the breaker is open (after 5 failures in a row, nothing
is sent for 5 s, then one probe); `drop`, a write dropped because its epoch was never read on this
instance (eager epochs only) or the write queue refused it; `collapse`, the REST response cache moving
its global epoch past 1 000 pending bumps. Refused invalidations stay pending and are resent every
second. At startup a `SPRING` cache logs a warning when `spring.application.name` is missing or when a
cache holding per-path or per-type epochs has no entry TTL (those keys expire only through it). An `EnrichmentView` given a `meterRegistry` records,
tagged `type`:

| Meter | Type | Counts |
| --- | --- | --- |
| `shiguchi.enrich.view.fanout` | summary | roots one entity change re-enriches (tag = the changed ref's name) |
| `shiguchi.enrich.view.overflow` | counter | entity changes not propagated for exceeding `maxFanOut` (tag = the changed ref's name) |
| `shiguchi.enrich.view.overflow.dropped` | counter | overflows dropped because the `overflow()` subscriber lagged |
| `shiguchi.enrich.view.missing.roots` | counter | roots a change re-enriches that the root loader no longer finds (emitted as `Enriched.deleted`) |
| `shiguchi.enrich.view.invalid.roots` | counter | roots skipped for not being a message of the plan's type or having no id |
| `shiguchi.enrich.view.failed.roots` | counter | roots given up on after retrying, emitted as `Enriched.failed` |
| `shiguchi.enrich.view.failed.propagations` | counter | entity changes whose roots were not all re-enriched because the index kept failing (the rest wait for the entity's next change) |
| `shiguchi.enrich.view.stale` | counter | results and deletes the index rejected as older than what it holds |

### In-process execution

An operation run through Spring's `ExecutionGraphQlService` bean (a request that is not a
`WebGraphQlRequest`) gets its caller from its Reactor context. The gateway wraps the bean, keeping
Spring Boot's own service as the delegate; web operations pass through it unchanged.

| Key (`GraphQlCallerContext`) | Type | Effect |
| --- | --- | --- |
| `METADATA` | `io.grpc.Metadata` | copied onto every backend call; `x-principal` dropped; `authorization` is the caller's own credential |
| `HEADERS` | `Map<String, List<String>>` | the inbound headers: `Authorization` when `METADATA` has none, `client.forward-headers` and tracing headers forwarded, read by header-reading fetchers |

Both keys are read from the Reactor context of the `execute` call or from the request's GraphQL
context (`configureExecutionInput`), the GraphQL context first. A value of another type is ignored
with a `WARN`. `x-principal` is the security context's principal, or `anonymous`. The class is
`EXPERIMENTAL` (since 1.0.0).

Without a caller `authorization`, an authenticated, non-anonymous caller's credential comes from
`UpstreamCredentialSource.authorizationWithoutRequest`. Its default refuses with
`UnsupportedOperationException` (one `WARN` per source), which fails the field: the backend is never
called without the credential the source would have sent. The BFF's source implements it.
In-process operations also pass the query limits; see [Limits](#4-limits).

### Introspection

`shiguchi.graphql.introspection`: `ENABLED` (default), `AUTHENTICATED` (non-anonymous principal
only), `DISABLED`. Decided per request. A refused operation that selects `__schema` or `__type` is
answered with a GraphQL error and not run.

### Other

| Feature | Key | Notes |
| --- | --- | --- |
| Document cache | `document-cache.*` | parsed and validated documents by query text; cleared on schema reload |
| Persisted queries | `persisted-queries.*` | SHA-256 registration; cleared on schema reload |
| DataLoader | `data-loader.*` | batch size, optional cross-request entity cache |

## 7. Configuration keys

All under `shiguchi.graphql`. See [configuration.md](configuration.md).

| Key | Default |
| --- | --- |
| `enabled` | `true` |
| `selection-projection` | `true` |
| `federation.enabled` | `false` |
| `federation.max-representations` | `100` |
| `fail-on-type-collision` | `false` |
| `limits.max-depth` | `0` |
| `limits.max-complexity` | `0` |
| `limits.max-stream-items` | `0` |
| `limits.default-list-size` | `10` |
| `limits.report-cost` | `false` |
| `limits.budget.per-minute` | `0` |
| `error-format` | `NATIVE` (`GRPC`, `NATIVE`) |
| `introspection` | `ENABLED` (`ENABLED`, `AUTHENTICATED`, `DISABLED`) |
| `incremental.enabled` | `false` |
| `live.enabled` | `false` |
| `live.min-interval` | `PT1S` |
| `live.max-per-principal` | `20` |
| `live.max-total` | `10000` |
| `live.refresh-interval` | `PT5M` |
| `live.max-concurrent-reexecutions` | `32` |
| `batch.max-operations` | `0` |
| `document-cache.enabled` | `false` |
| `document-cache.max-entries` | `2000` |
| `document-cache.expire-after-access` | `PT1H` |
| `persisted-queries.enabled` | `false` |
| `persisted-queries.max-entries` | `1000` |
| `persisted-queries.expire-after-access` | `PT1H` |
| `response-cache.enabled` | `false` |
| `response-cache.max-entries` | `2000` |
| `response-cache.max-size` | `64MB` (approximate JSON size of all entries; `SHIGUCHI` only) |
| `response-cache.max-entry-size` | `1MB` (a larger response is not stored) |
| `response-cache.stale-while-revalidate` | `PT0S` |
| `response-cache.vary-by-principal` | `true` |
| `response-cache.vary-headers` | `[]` |
| `response-cache.provider` | `SHIGUCHI` (`SPRING` = a cache of the application's `CacheManager`) |
| `response-cache.cache-manager` | none (the unique `CacheManager`); `SPRING` provider: the bean to use |
| `response-cache.cache-name` | `shiguchi-graphql-responses` |
| `data-loader.max-batch-size` | `0` (unlimited) |
| `data-loader.max-concurrent-batches` | `4` (0 = all at once) |
| `data-loader.max-children-per-key` | `0` (unlimited; a one-to-many key over it fails) |
| `data-loader.timeout` | `PT10S` |
| `data-loader.on-error` | `ERROR` (`NULL` resolves a failed key to null without an error; quote it in YAML) |
| `data-loader.cache.<TypeName>.ttl` / `.max-size` | `PT1H` / `10000` (cache map empty by default); `max-size` applies to the built-in provider only. `<TypeName>` is the GraphQL name, the proto full name (in brackets: `cache[rel.Customer]`) or a simple name only one type carries |
| `data-loader.cache.<TypeName>.refresh-after` | none; shorter than `ttl`: serve the cached entity and reload it in the background (both providers) |
| `data-loader.cache-provider` | `SHIGUCHI` (`SPRING` = cache `shiguchi-<GraphQL type name>` of the application's `CacheManager`; a missing cache fails startup, or logs an `ERROR` and serves the type uncached when a service brings it in later) |
| `data-loader.cache-manager` | none (the primary `CacheManager`); `SPRING` provider: the `CacheManager` bean to use |
| `data-loader.types.<TypeName>.endpoint` | none; names the endpoint whose loader serves the type when several declare one (loader only, not the Query field) |
| `compat-options` | empty; only value `graphql-1079` |

Counter `loader.conflicts` in the `shiguchi.graphql` meter namespace (tag `type`): a reload or late-loaded service brought a `loader_for` that conflicts with the type's current owner and was rejected. See [Several backends serve the same type](../guides/graphql-annotations.md#several-backends-serve-the-same-type).
