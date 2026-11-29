# sample-enrich-lambda

An AWS Lambda function that consumes orders from SQS and enriches each one with its customer through
Shiguchi's programmatic enrichment, with no HTTP server. The function:

1. Reads a batch of up to 10 SQS messages, each with a body like `{"id":"order-1","customerId":"cust-1"}`.
2. Enriches the whole batch in one `Enricher.enrich(plan, orders, metadata)` call. The DataLoader
   batches the distinct customer ids into **one** `ShopService/GetCustomers` gRPC call, and the
   customers the cache already holds are not requested at all.
3. Writes each enriched order to a `Sink`. The default `LogSink` prints one JSON line per order to
   stdout, which ends up in CloudWatch Logs.
4. Returns a partial batch response (`ReportBatchItemFailures`) that lists only the messages that
   failed, so SQS redelivers those and deletes the rest.

The handler (`EnrichOrdersHandler`) starts one headless Spring context per execution environment
(`EnrichmentRuntime`, `web-application-type: none`) and reuses it on every invocation. That keeps the
gRPC channels and the per-environment DataLoader cache (`shiguchi.graphql.data-loader.cache.Customer`,
TTL 10 minutes) alive between warm invocations. The `EnrichmentPlan` is built once:

```java
enricher.plan("Order")
        .include("id")
        .join("customer", c -> c.include("id", "name", "tier"))
        .build();
```

For the enrichment API itself, see the [enrichment guide](../../docs/guides/enrichment.md).

## Input and output

An SQS event (trimmed to the fields that matter):

```json
{
  "Records": [
    {"messageId": "msg-5", "body": "{\"id\":\"order-5\",\"customerId\":\"cust-1\"}", "eventSource": "aws:sqs"},
    {"messageId": "msg-6", "body": "{\"id\":\"order-6\",\"customerId\":\"cust-bad\"}", "eventSource": "aws:sqs"},
    {"messageId": "msg-7", "body": "{\"id\":\"order-7\",\"customerId\":\"cust-2\"}", "eventSource": "aws:sqs"},
    {"messageId": "msg-8", "body": "{\"id\":\"order-8\",\"customerId\":\"cust-bad\"}", "eventSource": "aws:sqs"}
  ]
}
```

When the backend fails the call for `cust-bad`, the function writes `msg-5` and `msg-7` to the sink:

```json
{"messageId":"msg-5","order":{"id":"order-5","customer":{"id":"cust-1","name":"Customer cust-1","tier":"gold"}}}
```

It then returns:

```json
{"batchItemFailures": [{"itemIdentifier": "msg-6"}, {"itemIdentifier": "msg-8"}]}
```

A message is reported as failed when:

- its body is not a JSON object (unparseable JSON, an array, a string). The other messages are still
  enriched.
- the enrichment of its order failed. A failed gRPC call fails every key it asked for, and a call
  only asks for the cache misses. With `cust-1` and `cust-2` already cached, the call above contains
  only `cust-bad`, so only its messages fail. If all three ids were cold, all four messages would be
  reported.
- the batch as a whole failed (a 25-second timeout, for example). Every parsed message is reported.

A customer the backend does not return resolves to `"customer": null` and is not a failure.

## SnapStart and CRaC

`template.yaml` enables SnapStart (`ApplyOn: PublishedVersions`). Lambda runs the init phase once
per published version, which builds the handler and so starts the Spring context. It then
snapshots the environment and restores the snapshot for each new execution environment.

- **No backend call during init.** The service runs in `STATIC` mode
  (`static-service-classes: ...ShopServiceGrpc`), so the descriptors come from the generated classes
  and not from server reflection. The init phase, and so the snapshot, needs no reachable backend.
- **No connection in the snapshot.** The handler implements `org.crac.Resource` and registers with
  `Core.getGlobalContext()`. It also keeps a static strong reference to itself, because CRaC holds
  resources weakly. Both `beforeCheckpoint` and `afterRestore` call `EnrichmentRuntime.resetChannels()`.
  That method takes every distinct gRPC `ManagedChannel` from the gateway's `GrpcRouteRegistry`
  (`allContexts()` → `getChannel()`) and calls `enterIdle()` and `resetConnectBackoff()` on each.
  `enterIdle()` closes the transports and drops the resolved addresses, so the next call resolves
  `BACKEND_HOST` again and opens a fresh connection. A snapshot can be restored many times, on
  other hosts, long after it was taken, so a socket captured in it would be dead, or shared by
  several restored environments.
- **Why not Spring's CRaC support.** The gateway's channels are not Spring `Lifecycle` beans, so
  `-Dspring.context.checkpoint` or Spring's automatic stop and restart would not touch them.
  Recreating the context after a restore would reset them, but it would also throw away the warm
  start that SnapStart exists for. Resetting the channels in place keeps the context, the compiled
  plan and the cache.
- **API status.** `GrpcRouteRegistry` is public but not covered by `@ApiStatus`, and
  `ManagedChannel.enterIdle()` is marked experimental in grpc-java. Both are calls that do not need
  reflection, but check them when you upgrade.
- **Between invocations.** A frozen environment can hold a connection the backend or a NAT has
  already closed. gRPC reconnects on the next call. To drop idle connections sooner, set
  `shiguchi.client.idle-timeout`.

The cache in the snapshot is empty, because no invocation runs before the checkpoint. Each restored
environment fills its own cache.

## Sharing the cache: Redis

The default cache lives in memory, one per execution environment, so concurrent environments each
fetch their own customers. To share one cache across all of them, switch the DataLoader cache to
Spring's `CacheManager` and back it with Redis (ElastiCache, for example). Customers are then stored
in the `shiguchi-Customer` cache:

```yaml
spring:
  cache:
    type: redis
    cache-names: shiguchi-Customer
    redis:
      time-to-live: 10m
  data:
    redis:
      host: ${REDIS_HOST}
shiguchi:
  graphql:
    data-loader:
      cache-provider: SPRING
      cache:
        Customer: {}   # TTL now comes from spring.cache.redis.time-to-live
```

This needs `spring-boot-starter-data-redis` and `spring-boot-starter-cache` (with `@EnableCaching`),
a function in the VPC of the Redis cluster, and a reset of the Redis connections in the CRaC hooks
too. The sample does not ship this setup. See the
[caching guide](../../docs/guides/caching.md#graphql-dataloader-cache) for the details.

## Build and deploy

From the repository root (run `./gradlew publishToMavenLocal` first on a fresh machine), package the
function as a Lambda zip:

```bash
./gradlew -p samples sample-enrich-lambda:buildZip
```

`buildZip` writes `build/distributions/sample-enrich-lambda.zip`, in the layout the Java runtime
expects: the compiled classes, the generated proto classes and `application.yml` at the root, and every
runtime jar under `lib/`. The Spring Boot fat jar (`bootJar`) is disabled, because Lambda does not
run `main` and cannot load nested jars. `assemble` depends on `buildZip`.

The zip is about 83 MB (92 MB unzipped). That is over the 50 MB limit for a direct upload, but
within the 250 MB unzipped limit for code deployed from S3, which is how SAM deploys it.

Deploy with the [AWS SAM CLI](https://docs.aws.amazon.com/serverless-application-model/latest/developerguide/install-sam-cli.html),
from `samples/sample-enrich-lambda`:

```bash
sam deploy --guided \
  --stack-name shiguchi-enrich-orders \
  --parameter-overrides BackendHost=shop.internal BackendPort=9090
```

`--guided` asks for the region and the deployment bucket once and saves the answers in
`samconfig.toml`. Later deploys need only `sam deploy`. The stack creates:

- the orders queue, with a dead-letter queue after 3 receives;
- the function (Java 21, 1 GB, 30 s timeout), with `BACKEND_HOST` and `BACKEND_PORT` set from the
  parameters;
- the `live` alias, which points to the published, SnapStart-enabled version;
- the SQS event source with `BatchSize: 10` and `ReportBatchItemFailures`.

The backend must be reachable from the function. For a private backend, add a `VpcConfig` to the
function. Try it:

```bash
aws sqs send-message --queue-url <OrdersQueueUrl> \
  --message-body '{"id":"order-1","customerId":"cust-1"}'
sam logs --stack-name shiguchi-enrich-orders --tail
```

## Tests

`./gradlew -p samples sample-enrich-lambda:test` runs the handler end to end, with no AWS and no Docker. It
starts an in-process gRPC backend on a random port, boots the real context from `application.yml`,
and feeds SQS events read from the JSON fixtures in `src/test/resources/events`. The tests check
that:

- four orders over three customers make one backend call, with the three distinct ids;
- a second invocation with the same customers makes no backend call;
- a failing customer fails exactly its messages;
- malformed bodies are reported and the rest are enriched;
- after the CRaC hooks run, the same channels are idle and the next invocation reconnects and
  succeeds.
