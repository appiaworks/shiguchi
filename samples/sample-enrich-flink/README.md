# sample-enrich-flink

A Flink 2.3 DataStream job that enriches a stream of orders with their customers through the
gateway's GraphQL `Enricher`, without a web server. The customer service is a plain gRPC service;
the gateway reads its schema by server reflection (DYNAMIC mode) and the `(shiguchi.graphql)`
annotations in [`shop.proto`](src/main/proto/shop/shop.proto) make `Order.customerId` a join to
`Customer`, loaded by `GetCustomers` in batches.

See the [enrichment guide](../../docs/guides/enrichment.md) for the `Enricher` API, plans, the
DataLoader cache and failure handling.

## What the job does

```
orders ──partitionCustom(customerId)──▶ EnrichOperator (parallelism 2) ──▶ enriched JSON
                                              │
                                              └──▶ side output "enrich-failed" (FailedOrder + error)
```

- **Routing.** Orders are partitioned by customer id, so a customer always lands on the same subtask
  and each subtask asks the backend for its own share of customers.
- **Batching per subtask.** [`EnrichOperator`](src/main/java/dev/appiaworks/shiguchi/sample/enrich/flink/EnrichOperator.java)
  buffers orders and flushes when the buffer holds `batchSize` orders, when a processing-time timer
  fires (`flushInterval` after the buffer's first order), at the end of a bounded input, and before a
  checkpoint barrier (so the buffer never needs to be state).
- **One plan, one call per batch.** The `EnrichmentPlan` is built once in `open()`. Each flush is one
  `enricher.enrich(plan, batch, metadata).block(...)`: the Enricher loads every distinct customer of
  the batch with one `GetCustomers` call, and none for customers already cached.
- **Per-type cache.** `shiguchi.graphql.data-loader.cache.Customer` (`ttl: 10m`, `max-size: 100000`)
  in [`application.yml`](src/main/resources/application.yml): a customer loaded by one batch serves
  every later batch on the same TaskManager.
- **Permanent failures to a side output.** An order whose enrichment failed for good goes to
  `EnrichOperator.FAILED` as a `FailedOrder` carrying the error; the rest of the batch is emitted
  normally. A failed backend call fails every key it asked for, and failures are not cached.
- **Transient failures fail the task.** A gRPC `UNAVAILABLE`, `DEADLINE_EXCEEDED`,
  `RESOURCE_EXHAUSTED` or `ABORTED`, or a timeout or I/O error anywhere in the failure's cause chain,
  means the backend is down, not that the order is bad. The operator
  throws instead, and Flink restarts the task from the last checkpoint under its restart strategy, so
  an outage does not write every order off to the side output. The demo backend fails `cust-bad` with
  `INTERNAL` (permanent) and `cust-down` with `UNAVAILABLE` (transient).
- **Event time is kept.** Each buffered order keeps its timestamp, and its enriched order is emitted
  with it. The buffer is flushed before a watermark is passed on, so no order comes out behind a
  watermark that has passed it, and event-time windows downstream do not drop it as late.

## One Spring context per TaskManager (ref-counted)

The `Enricher` lives in a Spring context (the gateway's autoconfiguration builds the schema, the gRPC
channels, the batch loaders and the cache). Starting one per subtask would multiply channels and
caches, so [`SharedSpringContext`](src/main/java/dev/appiaworks/shiguchi/sample/enrich/flink/SharedSpringContext.java)
holds one headless context (`WebApplicationType.NONE`) in a static, reference-counted holder:

- `open()` of each subtask calls `acquire()`: the first one starts the context, the others reuse it;
- `close()` calls `release()`: the last one closes the context.

The static lives in the class loader that loaded the job's classes. On a real cluster that is the
user-code class loader, so the scope is **one context per job per TaskManager**, and a restarted job
starts a fresh one. In a local MiniCluster (the tests, `./gradlew run`) it is the JVM.

This is an interim pattern: it exists because the `Enricher` currently needs a Spring context. Once
a Spring-free enrichment engine is available, the operator can build it directly in `open()` and the
holder goes away.

## Example

Input (`EnrichFlinkJob.sampleOrders()`, twelve orders, one for a customer the backend rejects):

```
Order(order-1, cust-1, 120.00)   Order(order-2, cust-2, 35.50)   ...   Order(order-8, cust-bad, 12.00)
```

Output of `./gradlew -p samples sample-enrich-flink:run` (batch size 4, parallelism 2; abridged):

```
enriched:2> {"id":"order-1","customerId":"cust-1","amount":120.0,"customer":{"id":"cust-1","name":"Ada Lovelace","tier":"GOLD"}}
enriched:1> {"id":"order-2","customerId":"cust-2","amount":35.5,"customer":{"id":"cust-2","name":"Grace Hopper","tier":"SILVER"}}
enriched:1> {"id":"order-5","customerId":"cust-4","amount":9.99,"customer":{"id":"cust-4","name":"Edsger Dijkstra","tier":"BRONZE"}}
...
failed:2> FailedOrder{orderId=order-8, customerId=cust-bad, amount=12.0, error=Loading Order.customer failed for key cust-bad: ... gRPC INTERNAL: customer store rejected cust-bad}
...
backend calls: [[cust-1, cust-3, cust-5], [cust-2, cust-4], [cust-bad]]
```

Eleven enriched orders from three backend calls; the repeated customers came from the cache.

## Run it locally

```bash
./gradlew publishToMavenLocal                       # from the repo root, once
./gradlew -p samples sample-enrich-flink:run        # local MiniCluster + in-process demo backend
```

Against your own customer service (it must expose server reflection and the same `GetCustomers`
contract):

```bash
./gradlew -p samples sample-enrich-flink:run --args="--backend localhost:9090"
```

`./gradlew -p samples sample-enrich-flink:test` runs the job on a MiniCluster (one TaskManager, two
slots) against an in-process backend on a random port, and checks the enriched output, the batching
(backend calls at most one per batch, distinct ids per call, no customer loaded twice), the cache,
the side output, that a transient failure fails the job, that timestamps survive the batching with no
order emitted behind a watermark, and that the context is created once and closed by the last subtask.
No Docker.

## Packaging for a cluster

In a job jar, make `flink-streaming-java` and `flink-clients` `compileOnly` (the cluster provides
them) and shade the rest. Flink's serializers reflect into JDK internals, so the `--add-opens` flags
in [`build.gradle.kts`](build.gradle.kts) belong in the cluster's `env.java.opts.all` too. Flink and
Spring Boot both bring an SLF4J backend: keep the cluster's and exclude the other from the job jar.
