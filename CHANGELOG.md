# Changelog

All notable changes to this project are documented here.

The format is based on [Keep a Changelog](https://keepachangelog.com/en/1.1.0/),
and this project adheres to [Semantic Versioning](https://semver.org/spec/v2.0.0.html).

## [Unreleased]

### Added

- `shiguchi.security.admin-authority`: the authority `DELETE /actuator/gateway-cache` needs (matched as `X`, `ROLE_X` or `SCOPE_X`); empty keeps "any authenticated caller".
- `shiguchi.cursus.postgres.statement-timeout`: a server-side time limit for the Postgres push store and broker statements. R2DBC has no per-statement timeout, so it is applied as the connection's `statement_timeout` for the time a connection is in use, then reset; off by default.
- Helm chart: `prometheus.enabled` (default `false`) adds the `prometheus` endpoint and the latency histograms to the chart's `applicationConfig`, which replaces the image's own metrics settings.

### Security

- Spring Boot 4.2.1 (from 4.2.0), which manages Tomcat 11.0.30 and so fixes GHSA-hjgg-fgrg-v37h (`RewriteValve`) for the servlet UI starter. Nothing here configures that valve.
- The `samples/` Gradle build now verifies third-party dependency checksums (`samples/gradle/verification-metadata.xml`), like the root build and `buildSrc`; this project's own `io.github.appiaworks` artifacts are trusted, not pinned.
- With `shiguchi.cursus.admin.role` empty, the `gateway-push` endpoint's writes now answer `401` to an anonymous caller on their own, instead of relying on the security chain; reads are unchanged.

### Changed

- **Upgrade note:** Spring Boot 4.2.1 no longer enables gRPC server reflection by default. A Spring gRPC backend that relies on it (route discovery does) needs `spring.grpc.server.reflection.enabled=true`; the samples set it.
- Less allocation per request: GraphQL responses and arguments of map-free types are no longer copied for map conversion, boxed integers are range-checked without `BigInteger`, and the REST authorizer arguments spell each name once. Behaviour is unchanged.
- The `GatewayPolicy` beans are looked up once after startup instead of on every request (about 2% of gateway CPU on REST). Prototype-scoped policies are still looked up per request.
- Request-path logging does no work when its level is off: the outbound gRPC logging interceptor no longer wraps calls without DEBUG or TRACE, the access log builds no line when `dev.appiaworks.shiguchi.access` is below INFO, and the gRPC proxy builds its DEBUG caller hint only when DEBUG is on.
- Cursus JDBC engine: a consumer-group claim sends its claim inserts and its reclaim updates as JDBC batches instead of one statement per event, which cuts the round trips of a large claim on a remote database. Behaviour is unchanged on H2 and PostgreSQL.
- Cursus JDBC engine: the schema adds indexes for the trim, the sweep and the group claim (history, tombstones, lapsed claims, claim keys, session, connection and trim-watermark expiry, and with the archive on `archived_until`). They are created at startup with `IF NOT EXISTS` where the database has it, so existing installs get them on their next start. **Upgrade note:** with `create-schema: false`, run the new `CREATE INDEX` statements from `JdbcPushSchema` yourself.

### Added

- Helm: optional `networkPolicy` (ingress limited to the HTTP and gRPC ports, optional egress allow-list with DNS) and `podDisruptionBudget` templates, both off by default.
- Gradle dependency verification: `gradle/verification-metadata.xml` (and one for `buildSrc`) pins SHA-256 checksums of every third-party artifact the build resolves. See CONTRIBUTING.md to regenerate.
- Helm: `jvm.maxDirectMemorySize` sets `-XX:MaxDirectMemorySize`, `96m` by default. **Upgrade note:** raise it together with `resources.limits.memory`; `""` restores the old behaviour.
- Helm: `image.digest` pins the image by content, `tmpSizeLimit` (`128Mi`) limits the `/tmp` emptyDir, and NOTES.txt warns when the ingress is enabled with `security.mode: PERMIT_ALL`.
- Access log settings, all off by default: `shiguchi.access-log.redact-query-params` masks the named query parameters, `structured-fields` attaches the fields as SLF4J key-values so structured log formats write them one by one, and `connection-details` adds `peerAddress` (when the remote IP came from `X-Forwarded-For`) and `aborted`. The observability guide now covers structured and asynchronous log output.

### Fixed

- Cursus `POSTGRES` broker: a subscriber that joined a topic while its last subscriber was leaving
  could be left on a dropped sink and receive no events.
- **Upgrade note:** REST requests with an unknown enum name now answer `400` `INVALID_ARGUMENT`, whatever `shiguchi.json.strict-input` says; there is no setting to turn this off. The name was dropped, so the backend received the default value while a `GatewayAuthorizer` had seen the text. This includes a name in the wrong case (unless `case-insensitive-enums` is on), an empty value (`?status=`), a number in quotes (`"1"`, `?status=1`; send a JSON number in the body). A `REST_DOWNSTREAM` backend's own spelling is still accepted. A number an open enum does not declare is now sent to the backend instead of the default value, and a closed enum refuses it. Responses still tolerate unknown values. See [Enum values](docs/guides/json-types.md#enum-values).
- REST: with `shiguchi.rest.resource-etags`, `If-Match` could be ignored when the `etag` field, or the field the route's `body` names, had a custom `json_name`. The tag now reaches the backend, and a request carrying a different etag under either spelling answers `400`.
- Authorization: GraphQL nested loads (relationships, `_entities`) now run a custom `GatewayAuthorizer` and every `GatewayPolicy`, throttling ones included, on loaders whose route has no `auth_scopes` or `authz` rules. The authorizer sees the ids under the request field the backend receives, per batch for a list field and per key for a one-id-per-call REST loader. With `response-cache.vary-by-principal: false`, a scoped or ruled loader route now keys entries per caller.
- REST: snake_case path variables and query parameters were dropped or could be bound inconsistently. Query parameters that give one field two different values are now rejected with `400`.
- Authorization: `GatewayAuthorizer` arguments on REST now carry a request field under both its proto and its JSON name, and a repeated field sent more than once as a `List` of every value (`AuthzRuleResolver` checks each one). A query name with an empty segment (`doc_id.`) or one that descends into a scalar is ignored, and every source of a merge route receives the path's value.
- REST: a JSON request body that reads more than one way is now rejected with `400`: a key repeated at any depth, a field given under both its proto and its JSON name (one of them `null` included), two members of one `oneof`, or content after the JSON value. Keys of `map<...>` fields and of `google.protobuf.Struct`/`Value` are data, so `user_id` and `userId` may both appear there. Two members of one `oneof` are rejected wherever they come from: the body, query parameters, path variables, or GraphQL arguments. Before, the backend received only one of them while a `GatewayAuthorizer` was shown both. **Upgrade note:** a request that names another member than its path variable does now gets `400`.
- REST and GraphQL: a number, bool, array or object sent to a `string` or `bytes` field is now rejected with `400`, whatever `shiguchi.json.strict-input` says. It was dropped without a word, so the backend received an empty value where a `GatewayAuthorizer` saw one, and a `StringValue` or `FieldMask` received it respelled (`1e1` as `"10.0"`). Text with half of a surrogate pair and a bool sent to an enum are rejected too. **Upgrade note:** clients that send `{"id": 42}` for a `string` field must send `{"id": "42"}`.
- REST: a path variable bound to a `repeated` field is now rejected with `400` on every route; routes encoded straight to the wire ignored it. A query parameter without a value (`?id`) now binds nothing. It removed the body's value for that field although a `GatewayAuthorizer` was not shown the parameter, or failed with `500` on the direct routes.
- `ProtoJson`: a string such as `"1e-999999999"` for an integer field is refused at once instead of being expanded to its full length.
- REST and GraphQL: a number the backend would receive differently from how the request wrote it is now rejected with `400`, whatever `shiguchi.json.strict-input` says: an integer that is out of range, fractional, unparseable or spelled any way but plain decimal (`1.0`, `1e1`, `"007"`, `"+7"`, `"-0"`), a float that would overflow, or a bool other than `true`/`false`. **Upgrade note:** clients that relied on coercion (`"abc"` read as `0`) now get `400`. So does a `?pageSize=abc` or an overflowing one on a request with `page_request`, which was ignored before. A dotted query parameter into a map or `Struct` field is no longer dropped on routes encoded straight to the wire. Keys the gateway reads from a response and sends back in a nested load, `_entities` result match or enrichment keep their unsigned value: a `uint32` above 2147483647 or a `uint64` above 9223372036854775807 reaches the backend, and a `BatchLoader`, as written by proto3 (`3000000000`), no longer as a negative number. GraphQL responses are unchanged and still print such a `uint32` as a negative `Int` and such a `uint64` as a negative string; sending that negative value back as an argument or representation key is rejected. `Change` ids published for these entities must use the unsigned form.
- Authorization: for a codec request body (Avro) the authorizer now receives the decoded request as JSON in `body`, instead of nothing.
- GraphQL and REST no longer drop a request's own `pageSize`/`page_size`, `first`, `pageToken`, `after` or `sort` fields. They were removed as gateway convention arguments even when the request had no `page_request` or `sort_fields` to move them into, so the backend received defaults.
- GraphQL: proto `map<K,V>` fields now work at runtime. A response map (a JSON object upstream) is returned as the `[{key, value}]` entry list the schema declares, instead of failing with "type mismatch, expected LIST" and a null field; a mutation input entry list is turned back into a map for the upstream, instead of arriving as an empty map. Applies at any depth (nested messages, lists of messages, map values); the schema is unchanged.
- Cursus JDBC engine: every statement now has a query timeout, `shiguchi.cursus.jdbc.query-timeout` (default `60s`, `0` disables). A stalled database no longer pins the shared blocking pool until the driver gives up.
- Cursus JDBC and Postgres engines: the broker poll reads payloads only for topics this instance subscribes to, the Postgres broker skips decoding and row reads for topics without a local sink, the per-topic trim counters use a fixed striped array instead of an unbounded map (topics sharing a stripe share a count, so `trim-every` is a soft bound), and the JDBC append mints its id in one statement on H2 and Postgres.

### Security

- GraphQL relationships and `_entities` loaded a child type straight from its backend, so a caller who could not call the route that serves it (its `auth_scopes`, or its `authz` rules) could still read its data as a child of another field. A load made for a GraphQL request is now authorized per caller against the route that serves the loader (gRPC: the loader's route; REST: the GET route whose path matches the loader's endpoint), before the cross-request cache and the backend. Without `authz` rules the check runs once per batch; with rules it runs per key, and a denial fails only the keys it covers (an error on their field, null value, the other keys load). Routes with no scopes and no rules are unaffected. **Upgrade note:** a relationship to a scoped route now fails for callers without the scope. Loads with no caller (an enrichment run by a Kafka or lambda host) and bean loaders (`BatchLoaderDefinition`) are not checked.
- The release pipeline's image scan is now a gate: a fixable HIGH or CRITICAL Trivy finding fails the `image` job (after the SARIF report is uploaded). Accepted findings go in `.trivyignore` with a reason and an expiry.
- GraphQL persisted queries: query text sent with a `sha256Hash` must hash to it, otherwise the request fails with `PersistedQueryIdInvalid` and nothing is registered. Before, a client could register its own query under another query's hash and have other clients run it.
- The `sample-full` image now runs as `1000:1000` instead of root, its base image is pinned by digest, and `JAVA_TOOL_OPTIONS` carries `-XX:MaxRAMPercentage=65 -XX:+ExitOnOutOfMemoryError`. **Upgrade note:** a volume mounted into the container outside Kubernetes must be readable by uid 1000.
- Helm: the pod sets `seccompProfile: RuntimeDefault` and `automountServiceAccountToken: false` (value of the same name). **Upgrade note:** set it `true` for Spring Cloud Kubernetes discovery.

- Cursus consumer groups were not tied to the caller: any caller allowed to subscribe could join another principal's group, take over a member by its name (kicking its stream, or its STRICT lease) or acknowledge its events, losing them silently. An authenticated member's group is now private to its principal (stored as `<group>@<principal>`); anonymous members, as under the default `PERMIT_ALL`, keep the plain name. **Upgrade note:** groups of authenticated members are stored under the new name, so an existing group starts afresh at the topic's head and its unacknowledged claims are orphaned (drop the old group with `DELETE .../groups/{group}`); `GET .../groups`, seek and drop show and take the scoped name. Replicas of one service must authenticate as the same principal. Set `shiguchi.cursus.namespaces.<name>.shared-groups: true` to keep one group per name across principals.
- GraphQL federation `_entities` accepted any number of representations, each of which can cost a backend call, while the query cost budget counted the field once. A call is now capped by `shiguchi.graphql.federation.max-representations` (default 100, 0 disables) and a larger one fails with a GraphQL error without loading anything. **Upgrade note:** a router that batches more than 100 entities per call must raise the cap.
- HTTP passthrough (`REST_DOWNSTREAM`) routes now replace `x-principal` with the authenticated caller's name (`anonymous` when there is none), as the gRPC path already did. A backend that trusts the header was handed whatever the caller sent.
- The rate-limit key could be forged: `shiguchi.rate-limit.client-ip-header` defaulted to `X-Forwarded-For` and the leftmost entry, which the caller writes, was used. It is now empty by default (socket peer), and when set the client is the entry `shiguchi.rate-limit.trusted-proxies` (default 1) places from the right. **Upgrade note:** behind a proxy, set `client-ip-header: X-Forwarded-For` to keep per-client buckets; without it all callers share the proxy's address. Applies to the REST limiter, rules and GraphQL cost budgets.
- The console client_credentials token endpoint no longer returns the exception message of a failed exchange; it answers with a generic message and logs the details server-side.

- The push NDJSON export (`GET <cursus.path>/export`) was open to any authenticated user when `shiguchi.cursus.admin.role` was empty, and it dumps the archive across all namespaces. It now answers `403` until the role is set. With a role set, the `gateway-push` reads that return user data (messages, connections, jobs, audit, DLQ, sessions, groups, deliveries) need it too, as the writes and the export already did. **Upgrade note:** set `shiguchi.cursus.admin.role` to keep using the export.
- `DELETE` on the `gateway-cache` actuator endpoint (flush or evict the response cache) now always needs an authenticated caller, like `gateway-traffic`, instead of following the security mode.

### Changed

- GraphQL query cost now multiplies across nested list fields. A list field costs its own weight plus its children, times its `first` argument or `limits.default-list-size`, so `a(first: 100) { b(first: 100) { c } }` costs about 20 000 instead of 300 (it was added before). A list under a list is no longer sized by its parent's `first`; it uses its own or `default-list-size`. **Upgrade note:** with `limits.max-complexity` or `limits.budget` set, queries with nested lists cost more and may now be refused; raise the limit or lower `default-list-size`. The guards stay off by default (`max-complexity: 0`).
- Refusing a request for its size, media type or gRPC-Web framing no longer fills an exception stack trace.
- WARN lines that every request can trigger are now limited to 10 a minute per source: rate limiter and
  authorization policy failures, merge source failures, GraphQL upstream errors, federation representations,
  proto validation violations and BFF session lookups. Lines over the limit go to DEBUG, and the next WARN
  says how many were suppressed. Count errors from metrics, not from these lines. `shiguchi.warn-throttle.burst`
  and `window` change the limit, and `shiguchi.warn-throttle.enabled=false` turns it off.
- A `text/csv` response reuses the column layout built for its message type and options
  instead of walking the descriptor again for every response.
- Streamed responses no longer restore the thread-local context for every item. Server streams
  over REST, gRPC-Web and GraphQL and `google.api.HttpBody` downloads run their per-item step in
  `map`, so it costs less when Micrometer context propagation is on the classpath.
- Faster route lookup with many REST routes: the gateway replaces Spring Cloud Gateway's `RoutePredicateHandlerMapping` bean with a subclass that tests the path of its own routes before building their predicate chain. Routes are matched in the same order with the same results, and a handler mapping you define yourself is kept. The gateway's routes are also indexed by the literal leading segments of their path, read once after each route refresh, so a request only meets the routes that share its first segments: at 2 000 routes the lookup went from about 0.45 ms to flat (about 25 µs of mock-exchange overhead is all that remains), at 20 000 from about 25 ms. The gateway's route definitions now carry the metadata key `shiguchi.path-first`.
- **Behaviour change: unary gRPC calls now have a 30 s deadline by default.** `shiguchi.client.default-deadline` was `0` (disabled); a unary call that runs longer than 30 s now fails with `DEADLINE_EXCEEDED` (HTTP 504), including the ones push hooks make. If you have slower methods, set a longer `services[].deadline`, raise the default, or set `0` to get the old behaviour. A caller's `grpc-timeout` cannot extend it. Server streams, SSE, gRPC-Web streams, push `GRPC_STREAM` sources and the gRPC proxy are not affected. Client-streaming uploads and the `REST_DOWNSTREAM` timeout (`client.http-timeout`) change only if you set `default-deadline` yourself.
- gRPC proxy: messages are forwarded as raw bytes instead of being parsed and serialized again. A
  payload that is not valid protobuf is no longer rejected by the proxy; it reaches the other side
  unchanged and is rejected there.
- Cursus: recording a delivery or drop no longer takes one instance-wide lock or builds key strings; the per-event counts are kept in a concurrent map.
- Cursus Redis: publishing to a topic with history is one round trip instead of two when the store and the broker use the same Redis connection, the server is not a cluster and no archive is configured; the append script publishes the event. The channel message is unchanged. `PushStore` gains `appendAndPublish` and `appendWithIdAndPublish` default methods.
- Cursus Redis consumer groups: an idle wake-up is two round trips (one script, one read) instead of three; a missing group is created inside them. A pending entry whose event was trimmed or deleted is acknowledged and dropped, as under `ordering: KEY`.
- Cursus persistent sessions: a resuming subscriber's pending events are read from the store once and replayed from that read, instead of being counted and then read again.
- Cursus SSE and WebSocket: a live event is encoded once per instance and the bytes are shared by its subscribers, instead of once per subscriber. Frames on the wire are unchanged. Replayed events and consumer group deliveries are still encoded per connection.
- GraphQL push subscriptions: a live event is decoded once per subscription field and the envelope is shared by its subscribers, instead of once per subscriber. Responses are unchanged. The envelope a subscription fetcher returns is now read-only.
- **The GraphQL response cache is bounded by size:** new `shiguchi.graphql.response-cache.max-size` (default `64MB`) and `max-entry-size` (default `1MB`), measured as the approximate JSON size of a response. A response over `max-entry-size`, stored before, is now returned and not cached (both providers). With the default provider an entry is also dropped once past its TTL and stale window instead of staying until the `max-entries` bound evicts it.
- **Identical concurrent GraphQL queries share one execution:** with the response cache on, requests that miss on a key already being executed wait for that execution and answer `Cache-Status: shiguchi; fwd=miss; collapsed` (counter tag `result=coalesced`) instead of calling the backends again. Waiting requests skip the authorizer and policies, as hits do. Errors and failures are not shared.
- **BFF decoded-token cache:** still bounded at 10,000 entries, but past that it now evicts single entries instead of emptying itself, and an entry is dropped when its token expires.
- gRPC reflection aggregation: the file and symbol indexes are built once per route registry change instead of on every lookup.
- Cursus Redis archive: appending and tombstoning no longer use a script that touches keys in different cluster slots (CROSSSLOT on Redis Cluster). Keys are unchanged, so existing archives stay readable. The topic index entry is written right after the append, and a tombstone is a delete plus a hash write, so a crash between the two steps is repaired by retrying.
- Cursus hooks: `shiguchi.cursus.hooks.timeout` is also sent as a gRPC deadline, so a timed-out hook call is cancelled instead of left running.
- Cursus Kafka source: records wait for downstream demand before they are emitted, so the source buffer stays bounded under a slow consumer.

### Fixed

- REST response cache (`SHIGUCHI` provider): an answer fetched before a write, eviction, clear or schema reload is no longer stored after it, and a caller arriving after the invalidation no longer joins the older call.
- Merge routes: a source that fails with a gRPC status now fails the page with that status (503 for `UNAVAILABLE`, 504 for `DEADLINE_EXCEEDED`, ...) instead of a 500, and a `sort` field the rows do not have is a 400.
- Push: the in-memory store takes an event's id under the topic's lock, so concurrent publishes to one topic can no longer land in its history out of order.
- Push: the in-memory store's sweep drops lapsed connection registry rows. They were only dropped when something listed the connections, so an idle gateway kept them.
- Push: a session resuming with more pending events than the store's history window keeps the newest `max-queued` and drops every older one. It used to drop only the first window's worth and replay from there, which skipped the newest events, and a later ack lost them.
- Refreshing every service (`refreshAll`, the refresh endpoint without a name) probes each gRPC service's schema first and builds a new context only when it changed, instead of building one per service to compare.
- ProtoJson: the cap of 2 000 compiled types no longer counts serializers the collector already reclaimed, so a long-running process that loads many schemas does not hit it with garbage.
- Console: a request that fails for a reason other than a gRPC status (a malformed payload, for one) answers a generic message instead of the exception text, which could name Java classes. The detail is logged at DEBUG.
- gRPC channels are shut down when the application context closes (gracefully, up to 5 s, then forced). They were left to the JVM exit.
- gRPC proxy: a lookup racing a context refresh could cache the replaced context's method definitions again, and nothing evicted them. Such an entry is now dropped.
- GraphQL federation: a `__typename` with no `@key` is logged with control characters escaped and cut to 128
  characters; a client could forge log lines with it.
- A `COMMON` access log line could be broken or forged by a caller: a quote in `User-Agent` ended the `ua` field early, and control characters in the principal name were written as they were. Quotes and backslashes in `ua` are now escaped with `\`, and control characters are written as `\uXXXX`.
- The request id in SLF4J's MDC could be missing or belong to another request: it stayed on the thread that started a request and was removed on the thread that finished it. It is now set only while handling starts, on that thread. Log lines written from backend callbacks have no id instead of a wrong one; `docs/operations/observability.md` shows how to have it everywhere.
- A malformed JSON request body on a unary, merge or server-streaming route answered HTTP 500 with an `ERROR` stack trace; it now answers 400 `INVALID_ARGUMENT` (`Request body: ...`).
- A value of the wrong type in a request body, path variable or query parameter (`{"count":"abc"}` for an integer) answered HTTP 500; it now answers 400 `INVALID_ARGUMENT`, merge routes included. The upload line error no longer names Java classes.
- A request value of the wrong shape was dropped without an error and the backend got the request without it: a string or number for a message, a `repeated` field or a `map`, or an object or array for an enum. It now answers 400 `INVALID_ARGUMENT` naming the field.
- A request whose literal path segment was percent-encoded (`/v1/it%65ms/i1` for `/v1/items/{id}`) matched the Spring Cloud Gateway route but not the gateway's own, so it answered 200 with an empty body. Literal parts are now compared decoded, as the router does; `%2F` stays inside its segment and variables are captured as before.
- A unary gRPC call kept running on the backend after its HTTP caller disconnected or cancelled; the gateway now cancels it. A call shared by coalesced requests (response cache) keeps running for the callers that remain.
- gRPC proxy: flow control now reaches the other side of the call. The proxy requests the next
  message only when the receiving side is ready for it, so a slow caller slows down the backend (and
  a slow backend the caller). Before, the proxy read as fast as the sender could send and buffered
  what the receiver had not taken, without limit.
- gRPC proxy: cached method definitions are keyed by the service context itself instead of its
  identity hash code, which two contexts can share.
- Cursus Redis and Postgres brokers: a live event's payload was parsed and written again between instances, so number text (`1.10` to `1.1`, large decimals rounded to a double), escapes and whitespace could differ from what was published and from what a replay returned. The payload now arrives byte for byte. The wire format is unchanged, so instances of either version read each other.
- Cursus WebSocket: control frames (`pong`, `published`, `subscribed`, errors) queued without limit for a client that wrote but did not read. A connection with more than 1024 plus `connection.max-subscriptions` of them unread is now closed with 1008.
- Cursus `store: MEMORY`: topic histories were never removed and lapsed session cursors never swept, so memory grew with the number of topics seen. A sweep now runs once a minute, applies the history ttl to idle topics, forgets the emptied ones and drops lapsed cursors. A client resuming on a forgotten topic is still told of the gap (exactly for the last 10 000 forgotten topics, conservatively beyond). If you declare `MemoryPushStore` as your own bean, add `initMethod = "start"` to get the sweep.
- Cursus delivery log: records waiting for a store slower than the deliveries queued without limit. The queue now holds at most 10 000, besides up to 32 batches of 500 handed to the writer; the excess is dropped, logged and counted (`shiguchi.cursus.delivery.log.dropped`, `PushDeliveries.droppedRecords()`).
- Cursus delivery log: a store that stalled while deliveries trickled in ended the batch writer (`Could not emit buffer due to lack of requests`), after which nothing more was logged until restart.
- **Pooled buffers were leaked when a slow SSE client disconnected.** With keepalives on, the
  frames already written for the client were dropped without being released, and the cancellation
  could read further ahead on the backend stream while doing so.
- **Descriptors of a replaced schema are released:** caches keyed by message descriptor kept every earlier schema version of a reloaded service in memory. The gateway's call marshallers and compiled-class registry, and `protobuf-java-extras`' mapping caches, now hold them weakly and let them go once the old context is gone. The compiled programs and serializers of `ProtoJson`, `WireJsonTranscoder` and `JsonWireTranscoder` refer back to their descriptors, so they are held softly: unused ones are reclaimed when the heap needs the room, not at the next collection.
- With the default provider, the GraphQL response cache could store a query result that was in flight while a mutation evicted its service (or a schema reload emptied the cache), and serve it until its TTL ran out. Such a result is now returned to the callers already waiting and not stored.
- **Merge row cap:** `shiguchi.merge.max-rows-per-source` limits the rows a source that is read whole (unsorted, or HTTP) may return to a merge. One row more fails the request, under either failure policy. The default, 0, is no limit, as before.

## [1.1.0] - 2026-12-13

### Added

- **CSV responses (experimental):** with `shiguchi.rest.csv.enabled=true`, `Accept: text/csv` flattens a REST response to RFC 4180 CSV: nested messages become dotted columns, one repeated message field expands to rows, a `List*Response` yields one row per element. `?fields=` / `X-Fields` picks and orders the columns, `Accept` parameters `rows=` and `header=absent` tune the shape, and server-streaming routes stream header then one row per message (a failure after the first row aborts the transfer), and merge routes answer one CSV page, one row per merged record. A formula guard is on by default. `RestBodyCodec` gained default `encode(map, type, options)` and `streamEncoder(...)` methods; `ProtoCsv` is in `protobuf-java-extras`. See docs/guides/csv-responses.md.
- **Jackson 3 module for protobuf messages:** `protobuf-java-extras-jackson` (`ProtobufModule`, `EXPERIMENTAL`) lets a `tools.jackson` `ObjectMapper` read and write protos through `ProtoJson`, so a mapper produces what the gateway emits and accepts what it accepts, with your `ProtoJson` dialect and scalar codecs. `shiguchi-protobuf-jackson-spring-boot4-starter` registers it as a bean and uses the gateway's `ProtoJson` bean when there is one. `ProtoJson.parse(JsonParser, M)` reads a message from a parser, streaming where the tiers allow. See docs/libraries/protobuf-jackson.md.

### Changed

- **springdoc 3.2.1 and Jackson 3 in `shiguchi-openapi`:** springdoc 3.2.1 uses swagger-core 3.0.0, whose `Json`/`Yaml` mappers are Jackson 3 (`tools.jackson`) mappers, so the module now binds and serves downstream specs through Jackson 3. The openapi starter brings a matching springdoc, so nothing changes for a starter user. An application that pins its own springdoc must use 3.2.1 or later (an older one still hands out Jackson 2 mappers and fails at run time). `OpenApiCache.toJson` and `toYaml` no longer declare a checked exception.
- Dependencies: Spring Boot 4.2.0, Spring Cloud 2026.0.0, gRPC 1.86.0, Jackson 3.1.8, DGS 12.2.0, springdoc 3.2.1; the log4j and Lettuce test pins are gone because Boot 4.2 manages newer versions.
- **Smaller published artifacts:** javadoc jars no longer embed the JDK's web fonts, and `shiguchi-ui`'s sources jar no longer holds the built console assets (the classes jar still does).

### Fixed

- A GraphQL request with an explicit `null` argument (`field(flag: null)`, or a `null` variable) failed with a `NullPointerException` while building the `AuthorizationRequest`, before the backend was called. Null-valued arguments are now left out of `AuthorizationRequest.arguments()`, so an authorizer sees them as not sent, and the backend gets the field unset.

### Security

- Console UI bundle: `dompurify` 3.5.1 (GHSA-hrxw-jjj6-2g2j, GHSA-qm7q-q8h9-jg8q) and `minimatch` 11.0.10 (GHSA-3924-r96c-gp9w).

## [1.0.0] - 2026-11-30

### Changed

- **Actuator endpoint ids** are camelCase: `gatewayRoutes`, `gatewayTraffic`, `gatewayRefresh`, `gatewayRelationships`, `gatewayDiscovery`, `gatewayCache`, `gatewayPush`, `gatewayBffSessions`, so Spring Boot no longer warns at startup that the dashed ids contain invalid characters. The URLs do not change (`/actuator/gateway-routes` and so on): the gateway adds a `management.endpoints.web.path-mapping` default per endpoint, at the lowest precedence, so your own mapping wins. Existing configuration needs no change either: Spring Boot ignores dashes and case when it matches ids, so `gateway-routes` in `management.endpoints.web.exposure.include` or a `management.endpoint.gateway-traffic.*` key still applies. See docs/guides/security.md#actuator-endpoints.
- **API status:** the Cursus and BFF extension points and four `shiguchi-rest`/`shiguchi-core` types are promoted from `EXPERIMENTAL` to `STABLE` (since 1.0.0), so the compatibility gate holds them to the stable rules: `PushStore`, `PushBroker`, `PushArchive`, `PushSource`, `PushHook`, `PushEvent`, `PushDelivery`, `SourcedEvent`, `Topic`, `TopicPattern`, `Qos`, `PushException` and the `PushProperties` configuration model (`shiguchi-cursus`); `BffSessionStore`, `BffSessionAuthenticator`, `BffSession`, `BffLogin`, `BffSessionClaims`, `BffSessionKeys` and `BffSessionUnavailableException` (`shiguchi-bff`); `JwtPrincipalConverter`, `CookieSessions`, `CookieAuthenticated`, `CookieSessionEnded` and `ResponseCache` (`shiguchi-rest`); `GatewayHostedService` (`shiguchi-core`). The Cursus and BFF facades and built-in stores, the GraphQL extension points, `shiguchi-backend-support` and `GatewayPolicy` stay `EXPERIMENTAL`. See docs/operations/api-compatibility.md.
- **Newly marked `STABLE`:** these types were unmarked (internal by the policy) and are now `STABLE` (since 1.0.0): `AuthorizationRequest` (with `Surface`) and `GatewayErrorDetails` (with `FieldViolation`) in `shiguchi-rest`; `RouteDefinition` (with `IdempotencyLevel`, `GraphQlOperationType` and `Transport`; its `Builder` stays unmarked) in `shiguchi-core`; and the configuration models `BffProperties` (with its nested classes, `shiguchi-bff`), `ValidationProperties` (`shiguchi-validation`) and `DiscoveryClientProperties` (`shiguchi-spring-boot4-autoconfigure`). The compatibility gate now also checks `shiguchi-cursus`, `shiguchi-bff` and `shiguchi-spring-boot4-autoconfigure`, so their `@ApiStatus` types are held to the release-to-release rules. See docs/operations/api-compatibility.md.
- **Breaking:** `ResponseCache` is now `final`, so it can no longer be subclassed; its public methods are unchanged. Nothing in the project extended it.
- **GraphQL response cache key:** a per-caller entry is now keyed by the principal's name and its granted authorities, and every entry by the values of the `vary-headers`, so one name holding different authorities (a token re-issued with fewer roles) never shares an entry. Entries stored before the upgrade miss once.
- `CachingBatchLoader` (`shiguchi-graphql`) is now package-private; it was public but unmarked and not meant for use outside the module.
- **REST response cache on `SPRING`:** `DELETE /actuator/gateway-cache` and the per-service evict answer `-1` (the count of entries is unknown on a shared cache; invalidation is by epoch), and the endpoint reports no `entries` or `weightBytes` there. The endpoint now reports `provider` and `errors` on both providers (`errors` is always `0` on the built-in one), which otherwise answers as before.
- **DataLoader cache under `SPRING`:** a `CacheManager` with no `shiguchi-<Type>` cache for a type listed under `data-loader.cache` now fails startup, instead of failing loads of that type at run time. A type a service brings in after startup logs an `ERROR` and is loaded uncached; a `cache` key that names no type is still only logged.

### Added

- **GraphQL type names:** `(shiguchi.type).name` and the new `(shiguchi.enum_type).name` rename a proto message or enum in the GraphQL schema (an input becomes `<name>Input`; the name must be a valid GraphQL name). `graphql-type-prefix` now applies to proto services too (`DYNAMIC`, `STATIC`, `PB_FILE`), not only `REST_DOWNSTREAM`; an explicit name wins and gets no prefix, well-known types are never prefixed, and a type reached by services with different prefixes takes the prefix of the first service in `shiguchi.services` order, with a `WARN`. Configuration that names a type (`relationships[]`, `data-loader.types`/`cache`, `loader_for`, `resolves_type`, `parent_type`) accepts the GraphQL name or the proto full name. A rename also renames the federation entity. With none of this configured the schema is unchanged. See docs/guides/graphql-annotations.md.
- `shiguchi.graphql.fail-on-type-collision` (default `false`): fail the schema build when two different proto types would get the same GraphQL type name.
- **GraphQL enrichment without a query** (`Enricher`, `EnrichmentPlan`, `EnrichResult`, `EntityRef`, `BatchLoader`, `EnrichmentException`; `EXPERIMENTAL`): join a batch of protobuf messages or JSON maps with their related entities through the GraphQL loaders, chunking and per-type cache, with no query parsed or executed. Plans are built in code (`select`, `join`, `joinWith`, `onMissingKey`, `maxBatch`) or from a selection set (`fromSelection`); failures are reported per input index; metadata reaches every backend call. See docs/guides/enrichment.md.
- **Headless start:** with `spring.main.web-application-type: none` the gateway defaults `spring.cloud.gateway.server.webflux.enabled` to `false` and leaves out its HTTP routes and security chain, while services, schema, loaders, caches and the `Enricher` start, for Kafka consumers, batch jobs and stream operators.
- **DataLoader cache provider:** `shiguchi.graphql.data-loader.cache-provider: SPRING` keeps the per-type DataLoader cache in a Spring `CacheManager` (Redis, Caffeine, ...) under `shiguchi-<Type>` caches; `cache-manager` picks a named one. Per-type `ttl` and `cache.<Type>.refresh-after` (a stale entry is served while one background reload runs) apply under both providers, `max-size` only under the built-in one (`SHIGUCHI`, the default). Under `SPRING`, writes carry generation checks so an older backend answer never overwrites a newer put or evict, and evicts leave tombstones honoured by every instance on the cache; a put the cache refuses leaves a tombstone in its place, and a refused evict moves the type to a new epoch (applied locally at once, resent every second). Entries carry the shape their loader maps the type in (the entity's proto file closure and the service configuration), so an entry in another shape is a miss. The caches need an entry TTL: per-type epoch keys expire only through it, so the store must not evict keys on its own (a Redis `maxmemory` evicting policy can bring invalidated entries back). A store error is never a request error: reads become misses, writes no-ops; after 5 failures in a row nothing is sent for 5 s, then one probe. Both bind cache metrics (`cache=shiguchi-<Type>`), plus `shiguchi.graphql.dataloader.cache.refresh{type,outcome}` (`outcome` = `success`, `failure` or `not_found`, an entity the backend no longer has, which is evicted) and `shiguchi.cache.store.errors{cache,op}` (`op` = `get`, `put`, `decode`, `breaker`, `drop`, `collapse`). See docs/guides/caching.md.
- **`DataLoaderCaches`:** put, evict and check DataLoader cache entries by type and id, under either provider; `put` and `evict` return false when the cache already refused the write, `put(type, id, Message)` maps the message as the gRPC loader does; `putAsync`, `evictAsync` and `evictAllAsync` complete once the write is handed to the cache.
- **Shared response caches:** `shiguchi.rest.response-cache.provider: SPRING` and `shiguchi.graphql.response-cache.provider: SPRING` (with `cache-manager` and `cache-name`, defaults `shiguchi-rest-responses` and `shiguchi-graphql-responses`) keep the REST and GraphQL response caches in a Spring `CacheManager`, shared by every instance. Invalidation (a REST write, a GraphQL mutation, an evict) moves an epoch instead of removing entries; each instance reads the epochs at most once a second, so another instance can serve an invalidated entry for up to about one second. Refused invalidations stay pending and are resent every second; past 1 000 pending REST path bumps the global epoch moves instead (`op=collapse`). Keys carry a fingerprint of the schema and of the service configuration that shapes responses; the REST cache stores the response's tag and gzipped body with it. The cache needs an entry TTL (per-path epoch keys expire only through it); the gateway warns at startup when it has none, and when `spring.application.name` is missing. `max-size` (REST) and `max-entries` (GraphQL) apply only to the built-in provider. See docs/guides/caching.md.
- `shiguchi.graphql.response-cache.vary-headers`: request headers whose values join the response cache key (a tenant header, say), for shared and per-caller entries alike.
- **Enrichment dependencies:** `EnrichmentPlan.Builder.trackDependencies()` (or `withDependencies()` on a built `EnrichmentPlan`) lists, per item, the entities it was built from, so a change to one entity can be applied to every document built from it.
- **Enrichment view** (`EnrichmentView`, `Change`, `Enriched`, `DependencyIndex`, `RootStore` with in-memory and Redis implementations, the latter in `dev.appiaworks.shiguchi.graphql.redis`; `EXPERIMENTAL`): keeps enriched roots current from a stream of roots (`roots`, or versioned `rootChanges`) and change streams per `EntityRef` kind (`ENTITY` type, `GROUP` one-to-many loader, `CUSTOM` join). Changes update the DataLoader cache, are coalesced per entity, and re-enrich every root built from the entity at any depth. Everything touching one root runs in order on one of `partitions` lanes. The output keeps running on errors and never completes: a failing batch, or a root whose joins failed transiently (by default the gRPC codes `UNAVAILABLE`, `DEADLINE_EXCEEDED`, `RESOURCE_EXHAUSTED`, `ABORTED`), is retried (`retry`, `retryOn`), then tried root by root, and a root that still fails is emitted as `Enriched.failed` with its `List<EnrichmentException>`, its index entry untouched and no partial document emitted. A root a change re-enriches that is no longer found emits `deleted`. Root deletes emit `Enriched.deleted(rootId, version)` and leave a versioned tombstone (24 h by default) that rejects a late re-enrich or an older write; the index orders writes by the root's version. `RedisDependencyIndex` and `RedisRootStore` (one name per view) apply each root's replace or remove as one atomic, version-conditional Lua script, so instances can share them; `RootStore` writes a root copy only when its version is newer. A change's dependents are streamed page by page, each page read retried. Fan-out above `maxFanOut` goes to `overflow()` (bounded by `overflowBuffer`); `name` registers the plan fingerprint (`DependencyIndex.registerFingerprint`/`retireFingerprint`) and migrates the index when the plan changes, resuming an interrupted migration on the next start and never migrating back from a newer plan; `reenrichAll` (returns the roots queued) and `reenrichFrom` (returns the roots re-enriched) run at `reenrichPerSecond`. Meters `shiguchi.enrich.view.{fanout, overflow, overflow.dropped, missing.roots, invalid.roots, failed.roots, failed.propagations, stale}`. `Enricher.loader(type)` exposes a type's batch loader. See docs/guides/enrichment.md.
- **Caller context for in-process GraphQL** (`GraphQlCallerContext`, `EXPERIMENTAL`): an operation run through Spring's `ExecutionGraphQlService` bean now reaches the backends as an HTTP request would. The principal comes from the Reactor security context; `GraphQlCallerContext.METADATA` (`io.grpc.Metadata`) and `GraphQlCallerContext.HEADERS` (`Map<String, List<String>>`), put in the Reactor context or the request's GraphQL context, supply the caller's metadata, its `authorization` and the forwarded headers (`client.forward-headers`, tracing). A caller's `x-principal` is dropped. Previously such an operation sent only `x-principal`. The gateway wraps the service bean; HTTP and WebSocket operations are unchanged. `GrpcMetadataPopulator.buildWithoutRequest` (`EXPERIMENTAL`) builds that metadata. See docs/guides/enrichment.md.
- **`UpstreamCredentialSource.authorizationWithoutRequest(authentication, route, callerMetadata)`** (a `default` method on the `STABLE` SPI): supplies the upstream credential for a call made without an HTTP request (an in-process GraphQL operation), asked on the same terms as the request methods. The default refuses with `UnsupportedOperationException`, which fails the call and is logged once per source as a `WARN`, so a source written for HTTP never lets an authenticated caller reach a backend without its credential. Existing sources compile and behave as before over HTTP. The BFF's source implements it and sends the session token (relayed or exchanged) as for a request. See docs/guides/security.md.
- **Query limits on in-process GraphQL operations**: an operation run through the `ExecutionGraphQlService` bean now gets `max-complexity`, the cost budget and `report-cost`, as `max-depth` already did. Its budget is the authenticated principal's (no client IP: anonymous callers, and every caller under `shiguchi.rate-limit.key: IP`, are not charged), and a refusal carries `extensions.retryAfter` with no header. HTTP and WebSocket operations are still priced and charged once. See docs/guides/graphql-annotations.md.
- Samples: `sample-enrich-kafka-opensearch` (protobuf values by default, JSON with `sample.kafka.format=json`), `sample-enrich-lambda`, `sample-enrich-flink`; `EnrichmentBenchmark` in `shiguchi-benchmarks`.
- **GraphQL schema readiness** (`GraphQlSchemaReadiness`, `EXPERIMENTAL`): `SpringApplication.run` can return before a backend that was down at startup is loaded, and until then its types are missing from the schema. `ready()` (`Mono<Void>`) completes, and `await(timeout)` returns, once every service under `shiguchi.services` has loaded and the schema and batch loaders have been rebuilt with it; `await` throws `IllegalStateException` naming the pending services on timeout. With discovery auto-registration on, it also waits for the first registry sync and for every service that sync routes (services the registry lists later are not waited for). Readiness is latched and is immediate with nothing to wait for. The Lambda and Flink enrichment samples wait on it before building their plan (the Flink operator no longer retries `plan` in a loop). See docs/guides/enrichment.md.

### Fixed

- **Security:** an actuator endpoint moved with `management.endpoints.web.path-mapping` now keeps its protection at the remapped path. The rules that always require authentication, even under `PERMIT_ALL` (`gatewayRefresh`, the writes of `gatewayTraffic`, the writes of `gatewayPush` and every method of `gatewayBffSessions` when those modules are enabled), matched only the default `/actuator/gateway-*` paths, so a remapped endpoint (`management.endpoints.web.path-mapping.gatewayRefresh: admin/refresh`) was served unauthenticated at its new path. The rules now follow the mapping, under the camelCase or the dashed key; unmapped endpoints are gated as before.
- Startup: a `DYNAMIC`, `PB_FILE` or `REST_DOWNSTREAM` service whose backend is still down once the application is ready now logs one `WARN` ("… still failing after startup") instead of an `ERROR` with a stack trace. The pending-load retrier runs next and reports what it does about it (background retry, `fail-fast`, or unavailable until a refresh); the stack trace is at `DEBUG`.
- Startup: Spring no longer warns that bean `configurationPropertiesValidator` (`GatewayPropertiesValidator`) "is not eligible for getting processed by all BeanPostProcessors"; the gateway's validator is now declared with the infrastructure role.
- Startup: `DYNAMIC` / `PB_FILE` services no longer log "Route load deferred … `cachedCompositeRouteLocator` …" with the REST/OpenAPI stack on the classpath, and are no longer read over reflection a second time once the application is ready. Registering their Spring Cloud Gateway routes published a route refresh while beans were still being created, which created the route locator early and ran into a bean cycle back to the route loader. The refresh now waits until every bean exists; Spring Cloud Gateway's own refresh at context start picks up the routes written before that.
- GraphQL type name collisions are now reported. Two proto messages or enums with the same simple name in different packages were silently merged into one GraphQL type; the gateway now logs one `WARN` per collision naming both full names and both services. The merge itself is unchanged unless `fail-on-type-collision` is set.
- GraphQL relationships: a failed load of a one-to-many relationship resolved to `[]`, indistinguishable from "no children"; it is now `null` (with the error reported), for every relationship shape. An id list with any failed id is `null` (the failures reported), never a partial list that reads as complete, both in GraphQL under `on-error: NULL` and in enrichment; an item with no list still joins `[]`.
- GraphQL relationships: a blank id (`""`) no longer triggers a backend load; blank entries of an id list are skipped.
- Enrichment and the DataLoader cache over renamed or prefixed GraphQL types: `Enricher.plan`, `loader`, `EnrichmentView.changes`/`versionField`, `DataLoaderCaches` and `data-loader.cache.<Type>` keys accept the GraphQL name, the proto full name or a unique simple name and reach the same loader and cache entries; dependencies and `EntityRef`s report the GraphQL name, and the `SPRING` cache is `shiguchi-<GraphQL name>`. With no rename or prefix nothing changes.
- DataLoader cache: the name lookup behind `DataLoaderCaches` no longer remembers names that resolve to no cached type (a caller passing arbitrary type names grew it without bound), and remembers at most 1 024 cached spellings.
- DataLoader cache: a schema reload that drops or renames a cached type now releases the old name's cache once every service has loaded; the built-in provider frees its entries and removes its `cache=shiguchi-<old name>` meters, and under `SPRING` the remote entries expire on the cache TTL. A type that comes back with the same loader now uses its new cache, so puts and evicts reach what loads read.
- gRPC channels are no longer leaked when a service's context is replaced or abandoned, which grpc-java reported as `ManagedChannelOrphanWrapper: Previous channel ... was not shutdown properly!!!`. A schema reload now shuts the old channel down gracefully (calls in flight finish) once the new routes are registered, unless the new context shares it, and puts the old context back if registering fails; a manual refresh shuts down the channel it opened only to compare an unchanged schema; a load whose registration or route publication fails puts back the context it displaced and shuts its own channel down; registering over an existing context shuts the previous channel down once the new routes are live; a channel pool that fails part-way shuts down the members it already built; and the startup retry no longer reloads a service the pending-load retrier already loaded.
- GraphQL relationships: a `resolves_type` or `resolves_many` field whose target type belongs to a service that has not loaded yet (UNAVAILABLE at startup, "Route load deferred … will retry") no longer fails the schema with "The field type 'X' is not present when resolving type 'Y'" and the application with it. The gateway leaves that companion field and its relationship out, and adds it back on the schema rebuild that follows once the owning service loads. Each schema build logs one summary line listing the fields it left out, grouped by missing type: at `INFO` while services are still loading, at `WARN` when none is, and a field left out while loading gets its `WARN` once if its type is still missing after loading ends.
- `RedisDependencyIndex`: documented that its replace and remove scripts touch `:rev:<entity>` keys they do not declare (all under the plan's hash tag, so Redis Cluster accepts them), and that servers or proxies that only allow declared keys are not supported.

## [0.29.0] - 2026-11-27

### Changed

- **API status:** 15 types are promoted from `EXPERIMENTAL` to `STABLE` (since 0.29.0), so the compatibility gate now holds them to the stable rules (no removal or signature change within a major; new interface methods only as `default`): `RateLimiter`, `RateLimitKeyResolver`, `UpstreamCredentialSource`, `GatewaySecurityCustomizer` and `GatewayRequestAttributes` (`shiguchi-rest`), `SchemaReloadListener` (`shiguchi-core`), and every public type of `protobuf-java-extras` (`ProtoJson`, `ProtoScalarCodec`, `ScalarSchema`, `ProtoTypes`, `MoneyValue`, `ProtoJsonException`, `JsonReadable`, `JsonWritable`, `GeneratedJson`). No code changed. Cursus, BFF, GraphQL extension points and `shiguchi-backend-support` stay `EXPERIMENTAL`. See docs/operations/api-compatibility.md.

- **Breaking (artifact coordinates):** `shiguchi-ui-spring-boot4-autoconfigure` is merged into `shiguchi-ui`, which now carries the auto-configuration (same packages, same properties). The two UI starters are unchanged and pull `shiguchi-ui` in; anyone depending on the autoconfigure artifact directly should depend on `io.github.appiaworks:shiguchi-ui`.
- **Breaking (artifact coordinates):** `shiguchi-validation-spring-boot4-autoconfigure` and `shiguchi-validation-spring-boot4-starter` are merged into `shiguchi-validation`, which now carries the auto-configuration (same packages, same properties). Replace either dependency with `io.github.appiaworks:shiguchi-validation`. `shiguchi-validation` is checked by the API gate: no type moved or changed.
- **Breaking (artifact coordinates):** `shiguchi-backend-support-jpa` is merged into `shiguchi-backend-support` (the classes keep their package, `dev.appiaworks.shiguchi.backend.jpa`; Jakarta Persistence is still `compileOnly`). Replace the `-jpa` dependency with `shiguchi-backend-support`. Both were `EXPERIMENTAL`.
- **Breaking (artifact coordinates):** `shiguchi-cursus-cli` is no longer published to Maven Central or listed in the BOM, and `jbang-catalog.json` is gone. The fat jar is still attached to each GitHub Release (`cursus-<version>-all.jar`); run it with `java -jar`, or `jbang <release URL>`. See docs/reference/push-cli.md.

- **Behaviour change (GraphQL schema):** a protobuf message that declares no fields (`message UnlinkResponse {}`) now gets one nullable `_placeholder: Boolean` field, on its object type and on its input type. Before, the field-less type made the schema invalid and the gateway failed at startup with `"UnlinkResponse" must define one or more fields`. Existing schemas change only where an empty message was already there; a message with fields gets nothing. Select `{ _placeholder }` (or `{ __typename }`) on an empty response, since an object type needs a selection; it resolves to `null`. In a nested empty input, `_placeholder` is optional and is dropped before the proto message is built. A message whose fields are all omitted by configuration is not an empty message and is unchanged. `google.protobuf.Empty` stays the `Void` scalar. See docs/reference/graphql.md.

### Fixed

- `resolves_type` on a `repeated` id field (`characterIds`, `monitoredRegionIds`) now generates a distinct list companion (`characters: [EveCharacter!]`) instead of a resolver named like the id field itself, which clashed. Ids resolve in order through the type's DataLoader; ids the loader does not return are dropped.
- Push over WebSocket: a `sub` frame whose `after` is not a valid event id now gets a `bad_request` error frame instead of being accepted silently, matching SSE (400), gRPC (`INVALID_ARGUMENT`) and GraphQL.
- A negative `pageSize`/`first` is now rejected with `400` (REST) / `BAD_USER_INPUT` (GraphQL) instead of being forwarded to the backend.
- GraphQL `totalCount` no longer reports `-1` (not computed) as a count; it is `null`, matching REST omitting `X-Total-Count`.
- GraphQL: `pageInfo.endCursor` (and `startCursor` from `prev_page_token`) is now the same `base64(token:index)` cursor as the edge cursors, so passing it as `after` works. It was the raw page token, which failed with `INVALID_ARGUMENT: Malformed page_token`. `after` also accepts a raw token again whatever its bytes.

### Added

- `publishAllPublicationsToNexusRepository`: publish a snapshot to your own Maven repository (`nexusUrl`, or `nexusBaseUrl` plus `nexusSnapshotRepository`, with `nexusUsername`/`nexusPassword` and `-PnexusVersion=x.y.z-SNAPSHOT`) to test downstream projects without publishing to Maven Central. Off unless configured; a non-SNAPSHOT version is refused. See docs/operations/deployment.md.

## [0.28.0] - 2026-11-21

### Added

- `shiguchi.graphql.limits.max-stream-items` (default `0`, unlimited): fails a server-streaming GraphQL query that yields more items than the cap, cancelling the upstream stream, instead of buffering it all. Subscriptions are unaffected.
- `shiguchi.graphql.data-loader.subscription-batch-window`: relationship fields on subscription events batch across events that arrive within the window (one batch call per loader instead of one per event). Off by default; adds up to one window of latency per event. Queries and mutations are unaffected.

## [0.27.0] - 2026-11-21

### Fixed
- A gateway and a Spring gRPC server in the same application no longer fail to start with `Found duplicate service implementation: grpc.reflection.v1.ServerReflection`. `GrpcReflectionAggregator` is no longer a bean (it was picked up as a `BindableService`); `GrpcProxyServer` builds it from the `GrpcRouteRegistry`. The public constructors are unchanged.

### Changed
- Six samples (`sample-validation`, `sample-static-schema`, `sample-jpa-backend`, `sample-rate-limited-gateway`, `sample-secured-gateway`, `sample-bff-spa/gateway`) serve their backend with Spring gRPC (`spring.grpc.server.port`) instead of a hand-built `ServerBuilder`. `sample-discovery-gateway` and `sample-merge-gateway` keep raw servers: they run several backend instances in one JVM.

## [0.26.0] - 2026-11-19

### Changed
- `GrpcUiSchemaDto.FieldSchema` gained a `relationships` component. The old canonical constructor remains as a compatibility constructor (empty list), so existing callers compile unchanged.
- A failed relationship (DataLoader) batch now reports a GraphQL error on each field waiting on it, with `extensions.grpcCode` (and `httpStatus`, `type`, `endpoint` for a REST loader). Before, the keys silently resolved to null. `shiguchi.graphql.data-loader.on-error: "NULL"` restores that (quote it in YAML: a bare `NULL` is YAML's null and leaves the default). A failed chunk no longer fails the other chunks of the same load, and more than 20 failed keys of one loader in a request are summarised in one error. A GraphQL response that carries errors is no longer stored by the response cache.
- A load split by `data-loader.max-batch-size` now runs at most `data-loader.max-concurrent-batches` (default 4, `0` = all at once) chunks at a time. One gRPC batch call is bounded by the new `data-loader.timeout` (default 10 s). REST loaders gain `max-batch-size` and `max-concurrency` (default 16).
- Startup fails when two endpoints declare a `loader_for` for the same GraphQL type, naming the type, both endpoints and the key to set. Pick the owner with `shiguchi.graphql.data-loader.types.<Type>.endpoint`. Before, one of them silently won.
- A `discovery-name` channel now logs a WARN for an instance whose `grpc-port` metadata is not a valid port, in every mode, and falls back to the registry port only under `PREFER`. The `GrpcServiceAddressResolver` Javadoc no longer says the gateway ships an implementation.

### Added
- GraphQL relationships without proto annotations, from four more sources, merged per field with the precedence suggested < proto annotation < OpenAPI `x-shiguchi-*` < YAML < bean: `relationships[]`, `batch-keys[]` and `loaders[]` per service in YAML; the OpenAPI extensions `x-shiguchi-references`, `x-shiguchi-field`, `x-shiguchi-has-many`, `x-shiguchi-batch-key` and `x-shiguchi-loader`; and `BatchLoaderDefinition` / `RelationshipDefinition` beans (all EXPERIMENTAL) for a loader that calls something other than a gateway upstream. See [Which way should I declare it?](docs/guides/graphql-annotations.md#which-way-should-i-declare-it).
- `REST_DOWNSTREAM` relationships and one-to-many fields: `rest-batch-loaders[]` accepts `group-by` (a grouped loader, `<Type>#by:<field>`), and a REST service's loaders are rebuilt when its schema reloads.
- `RelationshipSuggester`: lists id-shaped fields whose target type has a loader but no relationship, as `suggestions` in the report below. It never wires anything.
- `gateway-relationships` actuator endpoint (GraphQL module): every resolved relationship with its source, the loaders and batch keys, and the suggestions. See [observability](docs/operations/observability.md).
- Console output-schema view: an id field shows a badge per relationship (many-to-one or one-to-many, with a chip naming the source), including YAML, extension and bean ones. See [console](docs/reference/console.md).
- `samples/sample-graphql-relationships`: a runnable gateway that declares relationships through OpenAPI extensions, YAML and beans, with a test proving one batched call for many parents.
- Security guide: an [Actuator endpoints](docs/guides/security.md#actuator-endpoints) section listing which `gateway-*` endpoints are always gated and which follow the security mode. `gateway-cache`'s `DELETE` follows the mode, so it is open under `PERMIT_ALL` when exposed.

- One-to-many loaders: `group_by` on a `loader_for` method and `(shiguchi.field).resolves_many` (`type`, `field`, `loader`) on the parent's key field add a list field (`authors { books { title } }`) served by one batched call for all parents, however many there are. It is its own DataLoader (`<Type>#by:<field>`), never cached and not used by `_entities`. See [GraphQL annotations](docs/guides/graphql-annotations.md#one-to-many-fields).
- `shiguchi.graphql.data-loader.max-children-per-key` (default `0`, off): a parent key with more children than the cap fails instead of answering them.
- `shiguchi.graphql.data-loader.types.<Type>.endpoint` pins which endpoint's loader serves a type declared by several. A pin naming an endpoint with no `loader_for` for the type fails startup. A reload or late-loaded service that brings a conflicting loader is rejected (the current owner stays), logged at ERROR, and counted by `shiguchi.graphql.loader.conflicts` (tag `type`).
- `shiguchi.client.discovery-grpc-port` (`PREFER` default, `REQUIRE`, `IGNORE`) and a per-service `discovery-port-key`: how a `discovery-name` channel picks the gRPC port. `REQUIRE` skips instances without a valid port metadata (WARN) and reports `UNAVAILABLE` naming the key when none is left. The `grpc-port` key also matches `grpc.port`, `grpc_port` and `gRPC_port`, case-insensitively, in one helper, `DiscoveryMetadata.grpcPort(...)`, used by the resolver, the schema source selection and registry auto-registration.
- Backend-side Eureka publisher (`GrpcPortRegistrationAutoConfiguration`, `shiguchi.discovery.client.*`, off by default): a backend publishes its gRPC port (`grpc-port`, plus `shiguchi.type=grpc`) in its registration, from a property, a `GrpcServerPortSupplier` bean or an `io.grpc.Server` bean, and updates the live registration when the port is known only after startup. `GrpcPortPublisher.publish(int)` is public. Eureka is an optional dependency of the app, not of the library. See [service-discovery](docs/guides/service-discovery.md#publishing-the-grpc-port-from-the-backend).
- `shiguchi.discovery.client.hold-until-published` (default `true`) and `publish-timeout` (default `60s`): a backend whose gRPC port is known only after startup (a server on port 0) registers `STARTING`, keeps the health check handler from flipping it to `UP`, and moves to `UP` in the same update that publishes `grpc-port`, so a gateway never sees the instance without the port. When nothing is published within the timeout a WARN is logged and the instance goes `UP` without `grpc-port`. New `GrpcPortHold`. The guide now recommends `shiguchi.client.discovery-grpc-port: REQUIRE` on the gateway as the safety net.
- Kubernetes: the gateway reads a Service port named `grpc` (Spring Cloud Kubernetes copies it into the instance metadata as `port.grpc`, on by default) as the gRPC port, after every `grpc-port` spelling. No pod-side publishing is needed. `DiscoveryMetadata.KUBERNETES_GRPC_PORT` added.
- Backend gRPC port publishing detects a Spring gRPC server (`spring-boot-grpc-server`): a fixed `spring.grpc.server.port` is published at registration, and `spring.grpc.server.port=0` is published from `GrpcServerStartedEvent` through the existing hold. User suppliers and `shiguchi.discovery.client.grpc-port` still win.
- Backend gRPC port publishing for Consul (`spring-cloud-consul-discovery`): `ConsulGrpcPortAutoConfiguration` / `ConsulGrpcPortPublisher` write `grpc-port` (and the type key) into the service meta through a `ConsulRegistrationCustomizer`, and publish a late port by re-registering, Consul meta keys cannot contain a `.`, so the type key is published as `shiguchi_type` and the gateway's auto-registration reads both `shiguchi.expose` and `shiguchi_expose`; a re-registration Consul refuses is logged and `publish` returns `false`. Same `shiguchi.discovery.client.*` properties. New `GrpcPortSink` SPI implemented by both the Eureka and Consul publishers. Checked against a live Consul 1.19 agent.

### Fixed
- `shiguchi.graphql.federation.enabled=true` no longer fails startup with `type _Any not found in schema`. The federation types and the `_service`/`_entities` fields now come from the Apollo federation transformer through a `DgsFederationResolver`, and entities are tagged with their `__typename` so the `_Entity` union resolves.
- GraphQL subscriptions authenticated by a `connection_init` bearer now send that token to the backend as the call's `authorization`, as an HTTP request's own `Authorization` header already is, so a backend that validates the JWT itself accepts them. Not sent when an `UpstreamCredentialSource` bean exists (the BFF, a token exchange): that source decides the upstream credential. New `GrpcMetadataPopulator.hasCredentialSource()` (EXPERIMENTAL).

## [0.25.0] - 2026-11-15

### Added

- Method tags: `repeated string tags = 4` on `(shiguchi.method)` and `operation-tags` per `operationId` for `REST_DOWNSTREAM` services. They are carried on the route (`RouteDefinition.getTags()`, `tags` in the routes report) as facts for a policy hook or `GatewayAuthorizer`; inert unless something reads them.
- `GatewayPolicy` (experimental SPI): extra checks run in `@Order` order after the `GatewayAuthorizer` allows a request, all must pass, and an error or `null` denies. `ThrottledException(Duration)` throttles: REST 429 with `Retry-After`, gRPC-Web `RESOURCE_EXHAUSTED`, GraphQL error `RESOURCE_EXHAUSTED`. `AuthorizationRequest` gains `headers` (without `authorization` and `cookie`) and `surface`; the old constructor and `of(...)` stay.
- `shiguchi.exposure.expose-tags` (and a per-service `expose-tags`): an allowlist of method tags. When set, only methods carrying a listed tag exist; untagged methods are hidden and answer 404 (REST), `UNIMPLEMENTED` (gRPC-Web, gRPC proxy) or are absent (GraphQL, OpenAPI, reflection, routes report). Unset keeps everything exposed. See the "External vs internal deployment" section of the security guide.
- `shiguchi.grpc.security.mode: ENFORCE` (default `PASSTHROUGH`, unchanged): the native gRPC proxy port can require a bearer token, run the `GatewayAuthorizer` and `GatewayPolicy` chain on empty arguments, forward the verified principal as `x-principal`, close streams at token expiry with `UNAUTHENTICATED`, and deny methods with `authz` rules (the message is not decoded there). Bearer only; startup fails without a `ReactiveJwtDecoder`. New experimental SPI `ProxyCallGuard` in `shiguchi-grpc-proxy`, and `shiguchi.grpc.security.decision-timeout`.
- `shiguchi.rate-limit.rules[]`: rule-based rate limits as a built-in `GatewayPolicy`. A rule matches a method glob and/or a route tag, keys by principal (IP when anonymous), IP or a JWT claim, and has its own rate, burst and `cost`. All matching rules apply and the strictest denies with 429 `RESOURCE_EXHAUSTED` and `Retry-After` on every surface. Backend failure follows `redis.fail-open`, and a limiter that errors follows `shiguchi.rate-limit.rules-on-backend-error` (`ALLOW` default, or `DENY` for 429). No rules, no policy; the global limiter is unchanged. See [rate-limiting](docs/guides/rate-limiting.md).
- `samples/sample-policy`: a `REST_DOWNSTREAM` gateway whose access rules live in an editable `policy-rules.yml` that a `GatewayPolicy` reloads while it runs (require an authority for a tag, deny writes for a `readonly` scope, throttle a tag with 429; a bad edit keeps the previous rules). An `external` profile shows `shiguchi.exposure.expose-tags`: two instances from one build.

### Fixed

- GraphQL response cache with `vary-by-principal: false`: when a custom `GatewayAuthorizer` or any `GatewayPolicy` bean is present, every entry is now keyed per caller, also for routes with no scopes or rules (tags only, or nothing). Before, a shared entry served the second principal a hit without the authorizer or policies running. The REST response cache is read after authorization and is unaffected.
- GraphQL response cache with `vary-by-principal: false`: a root field whose method declares `authz` rules (without `auth_scopes`) was cached as one shared entry, so a second caller was served a hit without the authorizer running. Such fields are now keyed per caller, like `auth_scopes` ones.
- GraphQL subscriptions from a browser on a gated surface: with `shiguchi.security.surfaces.graphql.require-auth` (or mode `AUTHENTICATED`) the WebSocket upgrade returned 401 before `connection_init` could carry the bearer token, so the console's GraphiQL could not subscribe. The upgrade is now let through and the socket is gated: operations on an unauthenticated socket are refused with an `unauthenticated` error, a valid `connection_init` bearer authenticates it, an invalid one closes it. Plain HTTP stays gated.

## [0.24.0] - 2026-11-15

### Changed

- Console schema panel: required fields are highlighted (red bar, bold name, **required** pill) and the per-field "optional" label is gone; a **Required only** toggle hides the rest. An ID field with `(shiguchi.field).resolves_type` shows a **→ Type** chip that opens the target type's fields in place. `/api/schema` fields gain `resolvesTypes`.

### Fixed

- GraphiQL page: the access token is now refreshed 60 s before it expires (refresh-token grant, then client credentials), as in the console. The **Authorize** button turns amber with "Session expired – Authorize" once the token has expired and could not be renewed, instead of staying "Authorized ✓", and the sign-in panel opens when a refresh fails. A query answered with 401 is retried once with a freshly renewed token. Silent refresh no longer depends on the "remember" box: the client id of the current sign-in is kept in memory.
- Swagger UI: the Authorize dialog now pre-fills the configured `client-id` per `oauth2` scheme, however many schemes there are (a plugin added to `swagger-initializer.js`; previously the id was seeded only with a single scheme). An authorization-code flow with a `client-id` turns PKCE on unless `springdoc.swagger-ui.oauth.use-pkce-with-authorization-code-grant` is set.
- OpenAPI: one startup warning when `security-schemes` is set but `global-security` is empty, since "Try it out" then sends no token.

### Added

- OpenAPI: Swagger UI is easier to navigate with many services. Services are sorted top-level tags with descriptions, every operation has a summary (proto comment, else the method name in words), and with two or more backends a dropdown switches between "All services" and one document per backend (`/v3/api-docs/backends/{name}`, only that backend's schemas). `shiguchi.openapi.group-by-backend=false` turns the dropdown off; `springdoc.swagger-ui.urls` set by the application is kept.
- BFF: `upstream-token-mode: EXCHANGE` (RFC 8693) trades the session's access token for a narrower per-service token at the provider's token endpoint (`exchange.targets`, `exchange.default-target`, `exchange.extra-parameters`). Results are cached per session in process; a refused or failed exchange fails the call and never relays the broad token. `UpstreamCredentialSource` gains a default `authorization(request, authentication, route)`.

## [0.23.0] - 2026-11-14

### Added

- Service auto-discovery (opt-in, gRPC and REST): `shiguchi.discovery.auto-register.enabled=true` routes registry services whose instances carry `shiguchi.expose=true`. A `grpc-port` registers a `DYNAMIC` service (schema over reflection); `shiguchi.type=rest`, `openapi-path` or `openapi-url` registers a `REST_DOWNSTREAM` one (schema from the OpenAPI document, proxied to the instance). Metadata cannot set auth or mode, and an `openapi-url` on another host than the instance is refused unless `shiguchi.discovery.allow-foreign-openapi-host=true`. Include/exclude globs, a removal grace of 3 syncs, and `GET /actuator/gateway-discovery` listing why each service was skipped (`FOREIGN_OPENAPI_HOST` and `INVALID_OPENAPI_URL` among them). See the [service discovery guide](docs/guides/service-discovery.md#registering-services-from-the-registry).
- Console: the auth panel preselects the provider you used last (its id only, in `localStorage`; you still sign in again after a reload).
- Console: the top bar shows the Shiguchi version (`version` in `api/config`, read from the jar manifest).
- Console schema tab: a red `!` after the type of fields marked required by annotation (`google.api.field_behavior = REQUIRED`, `buf.validate` `required` or `string.min_len > 0`; proto3 itself has no required fields), tooltips on the type and the optional, repeated, map and oneof markers, a hover button that copies a field path (`items[].id`), and Expand all / Collapse all. `FieldSchema` in `api/schema` gains a `required` boolean.
- Console: an **output schema** button in the response header shows the response message structure beside the result.
- GraphiQL: the page uses GraphiQL 6's transport, so the response pane shows the HTTP status, time and size, and it no longer sends an `OPTIONS` probe before the first query.

### Fixed

- OpenAPI: `/v3/api-docs` and `/v3/api-docs.yaml` no longer drop `type` (and `format`) from schemas merged from an OpenAPI 3.1 downstream service. The 3.1 document was read correctly but written with the 3.0 serializer, so typed schemas came out as `{}` and Swagger UI showed no fields. New tests compare the served JSON and YAML with the downstream source.
- Console: server-streaming calls parse SSE frames with or without the space after `event:`/`data:` and with CRLF line endings, so a stream no longer shows nothing when the server omits the space.
- Console: a non-2xx response on a streaming call (401, 403, 404, 429, 503) now shows an error with its gRPC code instead of an empty stream, and a stream that ends without a completion event shows "Stream ended without a completion event" with the messages received so far. An UNAUTHENTICATED error offers a **Set or refresh credentials** button.
- GraphQL: with `error-format=NATIVE`, the error for an introspection query refused by `shiguchi.graphql.introspection` now also carries `extensions.code: BAD_USER_INPUT`.
- GraphQL: with `error-format=NATIVE`, a query refused by `limits.max-depth` or `limits.max-complexity` now also carries `extensions.code: BAD_USER_INPUT`, as syntax and validation errors do.
- GraphQL: with `shiguchi.graphql.error-format=NATIVE` (the default), syntax and validation errors raised by graphql-java now carry `extensions.code: BAD_USER_INPUT`, like backend validation failures do.

## [0.22.0] - 2026-11-13

### Fixed

- GraphiQL: `dgs.graphql.graphiql.enabled=false` now also switches the gateway's `/graphiql` route off (it only hid the console link before).
- GraphiQL: the page posted its queries to its own path instead of the GraphQL endpoint; it now uses `spring.graphql.http.path` (then `spring.graphql.path`, `dgs.graphql.path`, default `/graphql`).

### Added

- GraphQL WebSocket authentication from `connection_init`: a `{"Authorization": "Bearer <jwt>"}` payload is verified with the gateway's JWT decoder and converter (the same caller as the HTTP chain), so subscriptions from GraphiQL's Authorize panel run as the signed-in caller. A rejected token closes the connection; a payload without a token changes nothing. Bearer tokens only.
- GraphiQL subscriptions: when `spring.graphql.websocket.path` is set, the gateway's GraphiQL page runs subscriptions over `graphql-transport-ws` on the same origin, sending the Authorize credential in the `connection_init` payload. `api/config` gains `graphqlEndpoint` and `graphqlWebSocketPath`.
- GraphiQL: with the console enabled, `/graphiql` is now the gateway's own page, bundled into the console (no `esm.sh`), with an **Authorize** button offering the console's sign-in methods (bearer, API key, OAuth2 PKCE, client credentials) from `shiguchi.openapi.security-schemes`. The token is kept in memory and sent on every query. Under the strict console CSP; the stock page and its wider `shiguchi.headers.graphiql-content-security-policy` apply only when the console is off.
- gRPC console: the schema panel has an **OUTPUT SCHEMA** tab next to the input schema, showing the response message (
  `api/schema` methods now carry `outputSchema`).

### Fixed

- gRPC console: the Swagger and GraphiQL header links show only when those UIs are actually served (springdoc / DGS
  present and not switched off), not merely when the feature flag is on.
- Swagger UI: the Authorize dialog no longer pre-fills one scheme's `client-id` into every OAuth2 scheme. The id is seeded only when the configuration has a single `oauth2` scheme (Swagger UI's `initOAuth` is global); with several, set `springdoc.swagger-ui.oauth.client-id` or type the id.
- Console: a repeated number field (for example `repeated int64 ids`) starts with an empty row instead of `0`, and rows left empty are dropped from the request body instead of being sent as `null`.
- Console: a server-streaming call that completes with no messages shows "0 messages, stream completed OK" instead of a blank panel.

## [0.21.0] - 2026-11-13

### Added
- Docs: a GraphQL cookbook (one example per feature, curl and GraphiQL), the console reference page, scripted GraphiQL and Swagger UI screenshots, and console, GraphiQL and Swagger UI screenshots in the README.
- `scripts/ui-smoke`: a headless-Chromium smoke test that loads the gRPC console, GraphiQL and Swagger UI of a running gateway and fails on a blank page, a CSP violation or a console error. Runs nightly in CI; `sample-discovery-gateway` now also serves the console and GraphiQL.

- **Breaking (wire format):** REST errors are now RFC 9457 `application/problem+json` and GraphQL errors carry `extensions.code` and `fieldErrors` by default. Set `shiguchi.rest.error-format: GRPC` and `shiguchi.graphql.error-format: GRPC` to keep the old `{code, message, details}` / raw `details` shape.
- `shiguchi.rest.error-format: PROBLEM_JSON` (RFC 9457 `application/problem+json`, `BadRequest` flattened to `errors`) and `shiguchi.graphql.error-format: NATIVE` (`extensions.code`, `fieldErrors` with the GraphQL argument path). Both default to the current gRPC shape. A GraphQL error from a bare `StatusRuntimeException` now carries the backend's details too.
- `shiguchi.openapi.security-schemes.<id>.authorization-code.client-id` (also on `client-credentials`): a public OAuth2 client id the gRPC console pre-fills (a value saved in the browser wins) and Swagger UI uses when exactly one scheme sets it. No client secret property.
- gRPC UI: **from file…** loads the messages of a client-streaming call from an NDJSON or JSON-array file.
- gRPC UI: server-streaming responses keep only the last 1000 messages in the browser (the **keep last** field changes it, 0 = all) and can be written to an NDJSON file as they arrive (**save to file**, Chromium only).
- `shiguchi-backend-support` and `shiguchi-backend-support-jpa` (both `EXPERIMENTAL`): helpers for the
  backend behind a list method. `SortSpec` (allow-listed `sort_fields`, tie-breaker), `MaskSpec`
  (`read_mask` to columns), `PageWindow` / `PageCursor` (clamped page size, offset or keyset tokens,
  optionally HMAC-signed), `ProtoProjector` (builds messages from named values through the descriptor),
  `UnaryCalls.respond` (client errors become `INVALID_ARGUMENT`, not `UNKNOWN`) and, for JPA,
  `ProjectionQuery` (reads only the masked columns, offset or keyset paging, a filter and a count).
  Guide: `docs/guides/projections/jpa-example.md`; reference: `docs/reference/backend-support.md`; runnable in
  `samples/sample-jpa-backend`.

### Fixed

- gRPC console: OAuth2 authorization-code (PKCE) sign-in no longer hangs on "loading" under the default Content-Security-Policy. The popup's callback page now loads its script from a same-origin file (`oauth2-callback.js`) instead of an inline script that `script-src 'self'` blocked, and the origins of the configured `shiguchi.openapi.security-schemes.*.token-url` values are added to `connect-src` so the browser can exchange and refresh tokens with the identity provider. `script-src` is unchanged, a custom `shiguchi.headers.content-security-policy` still replaces the default untouched, and an empty one still disables the header.
- GraphQL: a Relay-style list query (`edges { node { ... } }`) no longer sends the connection's own fields
  (`edges`, `totalCount`) as `read_mask` paths, which made a backend that honours the mask return every
  field blank except the identity ones. The mask is now the selected node fields, as `?fields=` is on REST.

- GraphiQL rendered blank under the default `shiguchi.headers.content-security-policy`: the page loads its code from `esm.sh`, runs inline bootstrap scripts and starts Monaco workers from `blob:` URLs. `/graphiql` now gets its own policy, `shiguchi.headers.graphiql-content-security-policy`; the console and Swagger keep the strict one.
- `read_mask` reached the backend as a single path containing the text `{paths=[title]}` instead of `title`, so
  a backend that honoured the mask selected nothing. REST (`?fields=`, `X-Fields`) and the GraphQL selection-set
  pushdown both build the mask as `{"paths": [...]}`, and the conversion to `google.protobuf.FieldMask` treated
  that object as a string. It now keeps the paths as given.

### Changed

- gRPC UI: larger text (base font 13 to 15 px, the smallest labels 9-11 px to 11-12 px), and the global auth panel now opens in the page flow and pushes the main area down instead of covering it.
- gRPC console: the **Form** tab is now the default request input (JSON is the second tab) and the last choice is remembered per browser. Restoring a history entry keeps the current tab. Client-streaming calls get a *copy of #1* button.

## [0.20.0] - 2026-11-11

### Added

- `shiguchi.graphql.live.*`: `query ... @live` over WebSocket or SSE re-runs whenever a mutation through the
  gateway touches a service behind its root fields; throttled, de-duplicated and limited per principal; ends at the
  session end or token expiry of its caller. With `shiguchi.cursus.enabled`, mutations re-run the live queries of
  every instance through the Cursus broker (a shared engine is needed across instances), and a new
  `invalidated_by` option on `(shiguchi.graphql)` names exact Cursus topics whose events re-run a method's live
  queries. `live: false` keeps a method out of live queries. `max-concurrent-reexecutions` (32) bounds the re-runs
  at once; meters `shiguchi.graphql.live.*`. Without the push module invalidation stays in-process.
- `shiguchi.graphql.incremental.enabled`: `@defer` answered as `multipart/mixed` (draft 2022-08-24) to clients
  that send `Accept: multipart/mixed`; anyone else gets the complete JSON. `@stream` is not supported.
- `docs/performance.md`: ranked tuning guide for REST and GraphQL with the benchmark numbers behind each setting.
- Federation proto options. `(shiguchi.field)` gains `shareable`, `external`, `requires`, `provides`
  (emitted while federation is on; `requires`/`provides` are checked as selection sets) and `directives`;
  `(shiguchi.graphql)` gains `directives`; the new message option `(shiguchi.type)` (extension number
  50104) sets `keys` (one `@key` each, replacing the `batch_key` fallback), `unresolvable`, `directives`
  and `description`. `directives` appends raw SDL verbatim and is not validated by the gateway.
- GraphQL query cost. The `cost` proto option on `(shiguchi.graphql)` and `(shiguchi.field)`
  weights a field (default 1); a list field costs its weight times its `first` argument, else
  `shiguchi.graphql.limits.default-list-size` (10). `limits.max-complexity` now compares
  against this cost instead of a plain field count, `limits.budget.per-minute` gives each caller
  (principal, else client IP) a bucket of cost points per minute, in memory or in Redis, and
  answers an exhausted one with a `RATE_LIMITED` error, `extensions.retryAfter` and a
  `Retry-After` header (HTTP 200); `limits.report-cost` returns the cost in `extensions.cost`.
- `shiguchi.graphql.introspection: ENABLED | AUTHENTICATED | DISABLED`, decided per request.
  A refused operation that selects `__schema` or `__type` is answered with an error and not run.
  `AUTHENTICATED` is recommended for gateways reachable by untrusted clients.
- `shiguchi.graphql.batch.max-operations`: a POST whose body is a JSON array runs each element
  as its own operation (limits, introspection and budget apply per element) and answers an
  array of results in order. Off by default.
- `shiguchi.graphql.compat-options: [graphql-1079]` reads the `graphql.*` proto options
  (package `graphql`, extension number 1079, used by protos written for other GraphQL gateways)
  as aliases of `(shiguchi.graphql)` and `(shiguchi.field)`: `schema.type` (by name), `name`,
  `request.plucks` → `arg_fields`, `response.pluck` → `pluck`; `field.required`, `name`,
  `default`, `omit`, `description`. Off by default: a proto carrying them logs one INFO hint per
  file. On, the Shiguchi option wins when both are present, and fields with no counterpart
  (`RESOLVER`, `field.resolver`, the `service` option) are ignored with one WARN each. Routes
  bound through the alias carry `graphqlOptions: graphql-1079` in the routes report. Nothing is
  vendored; the options are decoded by number against the descriptors the proto brings along.
  New experimental type `dev.appiaworks.shiguchi.reflection.GraphQlOptionReader`;
  `RouteDefinition.getGraphQlOptionSource()`.
- GraphQL response cache (`shiguchi.graphql.response-cache.enabled`, off by default): a query
  whose root fields all resolve to a method with `(shiguchi.method).cache_ttl_seconds` is answered
  from memory for the smallest of those TTLs, without running the engine or any backend call.
  Keyed by document, operation, variables and, with `vary-by-principal` (default `true`) or
  `auth_scopes` on a root method, the caller. A response with errors is never stored. A mutation
  runs, then evicts every entry built from the services behind its root fields; a schema reload
  empties the cache. `stale-while-revalidate` (default `0s`) serves an expired entry while one
  background refresh runs; `max-entries` (default `2000`) bounds it. Every answered query carries
  `Cache-Status` (RFC 9211) and, on a hit, `Age`; counter `shiguchi.graphql.response.cache` tagged
  `result` = `hit`, `stale` or `miss`. New experimental type
  `dev.appiaworks.shiguchi.graphql.GraphQlResponseCacheConfiguration`.

### Changed

- **Breaking:** the proto options moved from package `shiguchi.api` to `shiguchi`, with shorter
  names, and a new umbrella file `shiguchi/annotations.proto` imports all of them at once
  (`import "shiguchi/annotations.proto";`). The individual files moved one directory up and stay
  importable on their own. Generated Java classes moved from `dev.appiaworks.shiguchi.proto.api`
  to `dev.appiaworks.shiguchi.proto`; the outer classes (`GraphQlProto`, `MethodProto`,
  `MergeProto`, `TopicProto`) keep their names. The message `GraphQlFieldRule` is now `FieldRule`,
  and its never-implemented `resolver` field (8) is removed and reserved.

  | Before | After |
  | --- | --- |
  | `import "shiguchi/api/graphql.proto";` | `import "shiguchi/graphql.proto";` or the umbrella |
  | `(shiguchi.api.graphql)` | `(shiguchi.graphql)` |
  | `(shiguchi.api.graphql_field)` | `(shiguchi.field)` |
  | `(shiguchi.api.method)` | `(shiguchi.method)` |
  | `(shiguchi.api.merge)` | `(shiguchi.merge)` |
  | `(shiguchi.api.topic)` | `(shiguchi.topic)` |

  The extension numbers (50100–50103, 50200) are unchanged, so upstreams compiled against the
  `shiguchi.api.*` options keep working in `DYNAMIC` and `PB_FILE` mode without a rebuild: the
  gateway decodes options by number. `STATIC`-mode consumers and anyone who imports the generated
  classes regenerate their stubs against the 0.20.0 `protos` zip and update the imports.

### Fixed

- gRPC web UI form: switching from the JSON tab keeps proto field names (`user_id`) and unknown keys instead of
  dropping them, and shows the parse error instead of an empty form; int64/uint64 fields keep their exact digits
  (as strings); a message cut off by the depth limit is edited as JSON.
- Cursus `REDIS` store over RESP2: Lettuce 7.1.0–7.6.x (Spring Boot 4.1.2 manages 7.5.2) merges
  the entries of a multi-entry stream read into one malformed message
  ([redis/lettuce#3800](https://github.com/redis/lettuce/issues/3800)). A group claim of several
  events then returns one, and the rest wait in the pending list until their ack deadline, so they
  are redelivered late and can reach the DLQ. It affects connections that speak RESP2: Redis older
  than 6, or a proxy or client setting that forces RESP2. Redis 6+ on RESP3 is not affected. Fix
  it by setting `lettuce.version` to `7.7.0.RELEASE` or later (Gradle:
  `io.lettuce:lettuce-core:7.7.0.RELEASE` or later). The cursus tests now run on Lettuce 7.9.0,
  since embedded-redis runs Redis 5 on Windows.

### Documentation

- GraphQL side-by-side against Protocol-Lattice `grpc_graphql_gateway` in `docs/comparison.md` (`shiguchi-benchmarks/comparison/lattice/`): with its cache off the two are within 8%.

## [0.19.0] - 2026-11-04

### Removed

- The Spring Boot 3 starters and auto-configuration (`*-spring-boot3-*`), deprecated in 0.18.0.
  Stay on 0.18.x for Spring Boot 3.5; `release/0.18.x` takes security fixes on a best-effort
  basis until May 2027. To move, use the `*-spring-boot4-*` artifact ids on Boot 4; the
  `shiguchi.*` configuration is unchanged.

### Changed

- The shared modules (`shiguchi-core`, `-rest`, `-graphql`, ...) now import the Spring Boot 4
  BOM, so their published POMs manage Boot 4 versions.
- All samples run on Spring Boot 4.
- **Breaking:** Jackson 3 (`tools.jackson`) replaces Jackson 2 everywhere, including the
  `protobuf-java-extras` API. `ProtoJson.write`, `JsonWritable.writeJson`,
  `JsonReadable.mergeJson` and the other serde methods that took a Jackson generator or parser now
  take `tools.jackson.core.JsonGenerator` / `JsonParser`, and no longer declare `IOException`.
  Jackson 3's exceptions are unchecked.
  To move:
  - Regenerate code made by `protoc-gen-java-extras` with this version's plugin. Classes generated
    by an older plugin no longer compile.
  - Pass a Jackson 3 `ObjectMapper` to `OpenApiBatchLoader`.
  JSON output is unchanged: the gateway keeps Jackson 2's property order and read limits.
  The OpenAPI merge still goes through swagger-core's Jackson 2 mapper, so Jackson 2 stays on the
  classpath through springdoc.

## [0.18.0] - 2026-11-03

### Deprecated

- The Spring Boot 3 starters (`*-spring-boot3-*`). 0.18.x is the last release line that ships
  them, and the next minor release removes them. `release/0.18.x` takes security fixes on a
  best-effort basis until May 2027. They now log a warning at startup. To move, use the
  `*-spring-boot4-*` artifact ids on Boot 4; the `shiguchi.*` configuration is unchanged.

### Security

- The build now tests the Boot 3 line on patched Tomcat, Netty 4.1, Jackson 2.21, Log4j and
  OpenTelemetry instead of the versions Boot 3.5 pins. Published POMs are unchanged: raise these
  in your own build, as [troubleshooting](docs/troubleshooting.md) describes.

## [0.17.0] - 2026-11-03

### Changed

- The published OCI image (`sample-full`) now runs on Spring Boot 4.1 instead of 3.5. An image
  derived from it, or stubs added to it, must work with the Boot 4 line. `shiguchi.*` configuration
  is unchanged.
- The Spring Boot 3 line is now best effort, because Boot 3.5 and Spring Framework 6.2 left open
  source support on 2026-06-30. We plan to remove it around May 2027. New work should use the Boot 4
  starters.
- Dependencies raised to their latest versions, among them gRPC 1.85.1, Jackson 2.22.4, springdoc
  3.2.0 (Boot 4) and 2.10.0 (Boot 3), Guava 33.8.0 and Caffeine 3.3.1.
- ClassGraph moved from 4.8 (end of life) to 5.0, the last line that runs on Java 21. An application
  that also uses ClassGraph 4 directly needs to port to the 5.x API.

### Fixed

- Documented the startup failure on Boot 4 with GraphQL under Boot's dependency management: the
  Boot 4.1 BOM holds json-path at 2.10 and DGS 12.1 needs 3.0. Set `json-path.version` to `3.0.0`
  ([troubleshooting](docs/troubleshooting.md)).

## [0.16.1] - 2026-11-01

### Fixed

- Cursus in-memory broker: a subscriber joining a topic at the moment its last subscriber left could
  attach to a discarded sink and silently receive nothing.
- BFF: a stream opened just as its session ended on the same instance stayed open until the next
  session check (`session-check-interval`) instead of ending at once. A session check now also runs
  when a stream starts being watched, so each bound stream makes one more store lookup.

## [0.16.0] - 2026-11-01

### Changed

- No library code has changed since 0.15.1. This release is the first minor to go through the new
  release pipeline.
- The `sample-full` image is now built natively on each platform instead of under QEMU emulation.

## [0.15.1] - 2026-11-01

### Fixed

- Cursus JDBC broker: an event appended while the first subscriber of an idle broker was joining
  could be skipped.
- GraphQL: right after a service loaded late, a request could resolve the new relationships to
  null. The DataLoaders are now registered before the schema is rebuilt.
- `auto-discover.spring-beans` found no routes for a `BindableService` written the usual way, a
  top-level subclass of `*ImplBase`, so the app started with an empty console. It now also works
  through proxies, no longer accepts a class just because its name ends in `Grpc`, skips gRPC's own
  health and reflection services and gateway-hosted services, and logs a `WARN` for a bean it cannot
  resolve.
- Docs: a failed refresh does not take the gateway out of rotation; `troubleshooting.md` said it did.

## [0.15.0] - 2026-10-30

### Added

- `shiguchi-ui-webmvc-spring-boot3-starter` and `shiguchi-ui-webmvc-spring-boot4-starter`: the gRPC
  console embedded in a servlet (Spring MVC) application, with no WebFlux on the classpath. It
  replaces the back-off warning a servlet application got from the WebFlux UI starter.
  See `docs/ui.md` and `samples/sample-grpc-ui-servlet`.

### Changed

- `shiguchi-ui` no longer brings `spring-boot-starter-webflux`; the WebFlux UI starter does.
- The console resolves its API, assets and OAuth callback relative to its own page, and sends
  `X-XSRF-TOKEN` from the `XSRF-TOKEN` cookie on its POSTs.

### Fixed

- A custom `shiguchi.ui.path` now serves the console's static assets under that path.
- The console's Swagger, GraphiQL, push and push-admin links include the application's context
  path (`server.servlet.context-path` or `spring.webflux.base-path`).
- The console's service list can be resized again: panel sizes were read as pixels, which pinned
  the sidebar at 40px.
- The console's editor no longer logs an `editorWorkerService` worker error on load.

## [0.14.1] - 2026-10-29

### Fixed

- GraphQL picks up services that load after startup (a `DYNAMIC` backend that was down at boot,
  or a refresh): the schema is rebuilt, and the new data fetchers, `loader_for` DataLoaders and
  their configured `data-loader.cache` entries are registered. Before, only what loaded at boot
  was served, and with no `loader_for` loader at the first request Spring GraphQL never consulted
  the batch loader registry again. While services are still pending, a cache entry with no matching type logs at INFO
  instead of warning.
- The UI starter no longer stops a servlet (Spring MVC) application from starting. The console
  needs WebFlux, so on a servlet application it now backs off and logs why.

### Security

- The `/grpc-ui` console bundles DOMPurify 3.4.17 or later, past its published advisories.

### Documentation

- Credentials for `DYNAMIC` reflection with a `GrpcChannelBuilderCustomizer`
  (troubleshooting), the JSON body `gateway-refresh` needs, and the console embedded in the gRPC
  server application.

## [0.14.0] - 2026-10-28

First public release. Shiguchi reads a gRPC service's schema at startup (server reflection,
classpath stubs or a descriptor file) and serves it from Spring Boot 3 or 4 as:

- REST/JSON with `google.api.http` transcoding, gRPC-Web, and a pass-through gRPC proxy.
- GraphQL with Apollo Federation, and an OpenAPI 3 document with Swagger UI.
- A built-in web console for trying calls.
- Avro to REST backends and for REST callers, and `REST_DOWNSTREAM` (OpenAPI) backends.
- Request validation with protovalidate.
- A backend-for-frontend (BFF) layer with sign-in, sessions and token relay.
- Cursus, an experimental push module (SSE, WebSocket, gRPC and GraphQL subscriptions) with
  memory, Redis and Postgres engines, the `cursus` CLI and the `@appiaworks/shiguchi-cursus-client`
  npm package.

The standalone `protobuf-java-extras` serde library and the `protoc-gen-java-extras` plugin ship
alongside. Artifacts are on Maven Central under `io.github.appiaworks`; see the
[README](README.md) to get started.
