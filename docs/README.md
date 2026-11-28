# Shiguchi documentation

Every guide in this folder, grouped by what you are trying to do. New to Shiguchi? Read the
[tutorial](getting-started/tutorial.md) first. Something not working? Search
[troubleshooting](operations/troubleshooting.md) for the message you see.

## Where to start

| If you want to... | Read |
| --- | --- |
| put REST, GraphQL and OpenAPI in front of a gRPC service | [tutorial](getting-started/tutorial.md), then [configuration](reference/configuration.md) |
| decide whether Shiguchi fits | [comparison](concepts/comparison.md) |
| fix a 404, a backend that does not load, or odd JSON | [troubleshooting](operations/troubleshooting.md) |
| run it in Kubernetes | [deployment](operations/deployment.md), [observability](operations/observability.md) |
| lock it down | [security](guides/security.md), then [bff](guides/bff/index.md) for browser apps |
| push events to clients | [push](guides/cursus/index.md), [push-cli](reference/push-cli.md) |
| join Kafka, Lambda or Flink records with related entities, without a query | [enrichment](guides/enrichment.md) |
| use the JSON serde or typed accessors without the gateway | [proto-serde-standalone](libraries/proto-serde-standalone.md), [protoc-java-extras](libraries/protoc-java-extras.md) |

## Getting started

- [tutorial.md](getting-started/tutorial.md): from a gRPC backend to REST, GraphQL, OpenAPI and a web console,
  one step at a time, with what each step did.
- [configuration.md](reference/configuration.md): every `shiguchi.*` property and the extension-point beans.
- [comparison.md](concepts/comparison.md): Shiguchi next to grpc-gateway (Go), proxy-based transcoders,
  Spring Cloud Gateway on its own and hand-written controllers, including when to pick one of those.
- [troubleshooting.md](operations/troubleshooting.md): symptoms, their causes and how to confirm them, keyed
  on the exact messages the gateway logs or returns.

## Shaping the API

How a proto contract becomes the HTTP surfaces.

- [http-annotations.md](guides/http-annotations.md): `google.api.http`: verbs, path templates, `body`,
  `additional_bindings`, binary bodies, unknown query parameters.
- [graphql-annotations.md](guides/graphql-annotations.md): the `shiguchi.*` proto options:
  `(shiguchi.graphql)`, `(shiguchi.field)` and `(shiguchi.method)`.
- [enrichment.md](guides/enrichment.md): join batches of records (Kafka, Lambda, Flink) with related
  entities through the GraphQL loaders and cache, with no query; keeping enriched documents fresh.
  Samples: `sample-enrich-kafka-opensearch`, `sample-enrich-lambda`, `sample-enrich-flink`.
- [architecture.md](concepts/architecture.md): the components between clients and backends, and one request end to end.
- [transcoding.md](concepts/transcoding.md): how schemas are discovered at runtime, the request flow, the
  serde tiers and the JSON mapping rules.
- [json-types.md](guides/json-types.md): dates, times, decimals, money, durations and numbers on every
  surface; string escaping and print options.
- [projections-paging-sorting.md](guides/projections/index.md): the `read_mask`,
  `page_request` and `sort_fields` conventions, with a Spring Data JPA backend.
- [merging.md](guides/merging.md): one sorted, paged endpoint served by several backends.
- [error-handling.md](guides/error-handling.md): the gRPC to HTTP status table and custom error bodies.
- [validation.md](guides/validation.md): protovalidate constraints checked at the gateway or in your
  gRPC server.

## Other client surfaces

- [grpc-web.md](guides/grpc-web.md): gRPC-Web and Connect clients in the browser without a separate proxy.
- [avro.md](guides/avro.md): Avro to `REST_DOWNSTREAM` backends and for REST callers.
- [ui.md](guides/ui.md): the embedded `/grpc-ui` console, with screenshots.

## Backends and traffic

- [service-discovery.md](guides/service-discovery.md): Eureka, Consul, Kubernetes or DNS; balancing
  across instances; rolling deploys and versions.
- [resilience.md](guides/resilience.md): retries, the retry budget, hedging, circuit breaking,
  concurrency limits and channel pools.
- [caching.md](guides/caching.md): HTTP caching headers, the response cache, request coalescing, etags,
  compression, and the GraphQL document cache.
- [rate-limiting.md](guides/rate-limiting.md): per-caller token buckets on REST and GraphQL, in memory
  or in Redis.

## Security

- [security.md](guides/security.md): the JWT resource server, per-surface gating, scopes and claims,
  what backends receive, TLS to backends, your own filter chain. The default posture is in
  [SECURITY.md](../SECURITY.md).
- [bff.md](guides/bff/index.md): browser sign-in with a session cookie (experimental): threat model, setup,
  sessions, refresh, CSRF, logout and revocation.

## Push messaging (Cursus)

Experimental: the shape may change in a minor release.

- [push.md](guides/cursus/index.md): server-to-client messaging over SSE, WebSocket, gRPC and GraphQL
  subscriptions; topics, namespaces, delivery guarantees, engines, authorization, administration.
- [push-cli.md](reference/push-cli.md): the `cursus` command line: install, profiles, every verb, exit codes.
- The npm client: [shiguchi-cursus-client-js](../shiguchi-cursus-client-js/README.md).

## Running in production

- [deployment.md](operations/deployment.md): the Helm chart, the `sample-full` image, your compiled stubs in
  the image, JVM tuning and the AOT cache.
- [observability.md](operations/observability.md): Micrometer metrics, Prometheus and the
  [Grafana dashboard](grafana/shiguchi.json), OpenTelemetry tracing, call logging, health and
  readiness, the routes endpoint.
- [performance.md](concepts/performance.md): what to change when latency or throughput matters, ranked,
  with the measurement behind each setting.

## Libraries without the gateway

- [proto-serde-standalone.md](libraries/proto-serde-standalone.md): `protobuf-java-extras`: the same JSON
  dialect and type converters from plain Java, without Spring or gRPC.
- [protoc-java-extras.md](libraries/protoc-java-extras.md): the protoc plugin that adds Java-typed accessors
  (`getDepartsOnAsLocalDate()`) to generated classes.
- [api-compatibility.md](operations/api-compatibility.md): which types carry a compatibility promise and the
  build gate that enforces it.

## Design notes

Background on why things are built the way they are. They record decisions and history, so
read the guides above for current behaviour.

- [design/push.md](../design/push.md): Cursus: prior art, vocabulary, SPIs, QoS and sessions.
- [design/bff.md](../design/bff.md): the BFF: decisions, the threat model and the build plan.

## About the project

- [README](../README.md): what Shiguchi is. [Quick start](getting-started/quick-start.md), [features](getting-started/features.md) and [compatibility](operations/compatibility.md) hold what it used to carry.
- [CHANGELOG.md](../CHANGELOG.md): release history.
- [CONTRIBUTING.md](../CONTRIBUTING.md): build, test and pull request guidelines.
- [SECURITY.md](../SECURITY.md): the security model and how to report a vulnerability.
- [shiguchi-benchmarks](../shiguchi-benchmarks/README.md): JMH suites and reference numbers.
- [brand/](brand/README.md): the logo and how to use it.
