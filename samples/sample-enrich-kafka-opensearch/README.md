# sample-enrich-kafka-opensearch

A headless Spring Boot app that reads books from Kafka, adds each book's author through Shiguchi's
programmatic enrichment, and indexes the results in OpenSearch. When an author changes, it rewrites
the documents built from that author. It runs with no HTTP server (`web-application-type: none`).

Each poll of the `books` topic goes through these steps:

1. Read a batch of records, each a serialized protobuf `Book` (`id`, `title`, `author_id`, from
   `src/main/proto`). With `sample.kafka.format=json` they are JSON objects like
   `{"id":"book-1","title":"...","authorId":"auth-1"}` instead.
2. Enrich the whole batch with one `Enricher.enrich(plan, books, metadata)` call. The DataLoader
   collects the distinct author ids into **one** `Library/GetAuthors` gRPC call. Authors already in
   the cache (`shiguchi.graphql.data-loader.cache.Author`, 10 minute TTL) are not requested at all.
   The Kafka header `tenant` goes to the backend as the gRPC metadata `x-tenant`.
3. Write every enriched book in **one** OpenSearch `_bulk` request. Each document carries a `deps`
   field listing the entities it was built from, such as `Author:auth-1`.
4. Send the records that failed for good, and the documents OpenSearch refused for good, to
   `books-dlq`.
5. Commit the offsets, but only once the bulk request and the dead letters have succeeded. If either
   fails, nothing is committed: the consumer goes back to the start of the batch and tries again
   (at-least-once delivery).

A failure is sorted before anything is written. `UNAVAILABLE`, `DEADLINE_EXCEEDED`,
`RESOURCE_EXHAUSTED` and `ABORTED`, or a timeout or I/O error anywhere in the failure's cause chain,
mean the backend is having trouble, not that the record is bad. One of those anywhere in the batch throws before the bulk request, so the whole
batch is retried and nothing goes to the DLQ: an outage does not empty the topic into `books-dlq`.
Any other status (`NOT_FOUND`, `INVALID_ARGUMENT`, `INTERNAL`...) is permanent, and only that record
is dead-lettered.

The bulk request is checked item by item. A 2xx is written. A 409 (a newer write of the same document
got there first) counts as written. A 429 or 5xx item is sent again, up to 3 attempts in all with a
doubling pause, and so is a whole request answered 429 or 5xx. Any other item status, such as a
mapping error, is a permanent rejection: that document goes to the DLQ and the rest of the batch is
committed, so one bad document does not stall the partition. Items still failing after the last
attempt make the bulk throw, and the batch is retried.

The plan is built once, at startup (`EnrichmentConfig`):

```java
enricher.plan("Book")
        .select("id", "title")
        .join("author", a -> a.select("id", "name"))
        .trackDependencies()
        .build();
```

`trackDependencies()` is what produces `deps`. To keep the sample to two containers, the author
service (`AuthorBackend`) runs in the same process on port 9095. In production it would be a separate
gRPC service. For the enrichment API itself, see the
[enrichment guide](../../docs/guides/enrichment.md).

## Run it

Kafka (KRaft) and OpenSearch (security off) run from the compose file in this folder:

```bash
docker compose -f samples/sample-enrich-kafka-opensearch/docker-compose.yml up -d
```

From the repository root, publish the libraries once (see the
[samples README](../README.md)), then start the app:

```bash
./gradlew -p samples sample-enrich-kafka-opensearch:bootRun
```

Produce a few books with a `tenant` header. The values are protobuf, so a shell cannot type them
directly: the `produce` task reads JSON lines from stdin, parses each into a `Book` (proto JSON,
`authorId` or `author_id`) and sends its bytes, keyed by `id`:

```bash
./gradlew -q -p samples sample-enrich-kafka-opensearch:produce --args="--topic books --header tenant=acme" <<'EOF'
{"id":"book-1","title":"The Dispossessed","authorId":"auth-1"}
{"id":"book-2","title":"Kindred","authorId":"auth-2"}
{"id":"book-3","title":"Exhalation","authorId":"auth-3"}
EOF
```

Its options are `--topic` (default `books`), `--type book|author` (default `author` when the topic
name contains "author", else `book`), `--header name=value` (repeatable) and `--bootstrap-servers`
(default `localhost:9092`).

To use JSON values instead, start the app with `sample.kafka.format=json`
(`--args='--sample.kafka.format=json'` on `bootRun`) and produce plain JSON, with kcat for example:

```bash
echo '{"id":"book-1","title":"The Dispossessed","authorId":"auth-1"}' | kcat -P -b localhost:9092 -t books -H tenant=acme
echo '{"id":"book-2","title":"Kindred","authorId":"auth-2"}'          | kcat -P -b localhost:9092 -t books -H tenant=acme
echo '{"id":"book-3","title":"Exhalation","authorId":"auth-3"}'       | kcat -P -b localhost:9092 -t books -H tenant=acme
```

Or, still in JSON mode, with the console producer inside the Kafka container:

```bash
docker compose -f samples/sample-enrich-kafka-opensearch/docker-compose.yml exec kafka \
  /opt/kafka/bin/kafka-console-producer.sh --bootstrap-server localhost:9092 --topic books \
  --property parse.headers=true --property headers.delimiter='|'
# then type lines like:
tenant:acme|{"id":"book-1","title":"The Dispossessed","authorId":"auth-1"}
```

The log shows one `GetAuthors` per batch, with the distinct authors that batch names, such as
`GetAuthors [auth-1, auth-2, auth-3] (tenant acme)`. What a batch holds is whatever one poll
returns: records keyed by id spread over the topic's partitions, and books produced one by one often
arrive in separate polls, so you may see three single-author calls instead. If you produce the same
books again, no call is logged, because the authors come from the cache. To see the documents:

```bash
curl -s 'localhost:9200/books/_search?pretty'
```

## Input and output

A record on `books`, with header `tenant: acme`, is this `Book`, serialized (shown here as proto
JSON; with `sample.kafka.format=json` the value is this JSON text itself):

```json
{"id": "book-1", "title": "The Dispossessed", "authorId": "auth-1"}
```

In protobuf mode the decoded `Book` message goes to `Enricher.enrich` as it is; in JSON mode the
parsed map does. The output is the same either way. The document indexed under `books/_doc/book-1`:

```json
{
  "id": "book-1",
  "title": "The Dispossessed",
  "author": {"id": "auth-1", "name": "Ursula K. Le Guin"},
  "deps": ["Author:auth-1"]
}
```

The document holds what the plan includes, so `authorId` does not appear in it. An author id the
backend does not know (anything other than `auth-1` to `auth-3`) leaves `author` null. That is not
an error, as in GraphQL. A book with no author id (an unset `author_id`, or no `authorId` key) also
gets `author` null, and asks the backend nothing.

## Dead letters

A record goes to `books-dlq` unchanged when its enrichment fails or when its value does not decode:
not a protobuf `Book` with an `id` (or, with `sample.kafka.format=json`, not a JSON object with a
string `id`). It keeps its key, its value byte for byte and its original headers, and gets two more
headers:

- `dlq-error`: what failed, for example `Book.author key=broken-7: INTERNAL: author record corrupt: broken-7`,
  `not a protobuf Book with an id` (`not a JSON object with an id` in JSON mode), or
  `index rejected (400): mapper_parsing_exception ...` for a document OpenSearch refused
- `dlq-source`: where the record came from, as `books-<partition>@<offset>`

The rest of the batch is still indexed. The demo backend fails every author id that starts with
`broken-` with `INTERNAL`, a permanent failure, so this record goes to the DLQ:

```bash
echo '{"id":"book-9","title":"Lost","authorId":"broken-7"}' \
  | ./gradlew -q -p samples sample-enrich-kafka-opensearch:produce --args="--topic books --header tenant=acme"
kcat -C -b localhost:9092 -t books-dlq -f 'headers: %h\nvalue:   %s\n' -e
```

In protobuf mode `%s` prints the serialized `Book`, which is binary; the headers are the readable
part. (In JSON mode, produce the line with kcat as above and `%s` prints it back as it was sent.)

Author ids that start with `down-` fail with `UNAVAILABLE` instead, as if the author store were down.
A batch holding one is not indexed or committed: the consumer logs the failure, waits a second and
reads the batch again, for as long as the backend stays down.

Keep in mind that a failed backend call fails every author id in that call. A failed load is not
cached, so the next batch asks for it again.

## Author updates

The `author-updates` topic carries changed authors, each a serialized protobuf `Author` (`id`,
`name`), or a JSON object `{"id":"auth-1","name":"..."}` with `sample.kafka.format=json`. One with no
`id`, or that does not decode, is logged and skipped. Its consumer uses a group of its own, so it does
not depend on how far the books consumer has got. For each update it:

1. Calls `DataLoaderCaches.put("Author", id, author)`, with the decoded `Author` message itself (or
   the map, in JSON mode). The next books batch uses the new name with no backend call, even for an
   author it never loaded.
2. Sends one `_update_by_query` that rewrites `author.name` in every document whose `deps` contains
   `Author:<id>`, with a painless script and the new name as a parameter.
3. Commits the offset once both steps have succeeded. The update uses `conflicts=proceed` and is run
   again while OpenSearch reports version conflicts (documents written while it ran), up to 3 runs.
   A reply with `failures` or `timed_out` throws, so the update is not committed and comes back.

```bash
echo '{"id":"auth-1","name":"Ursula Le Guin"}' \
  | ./gradlew -q -p samples sample-enrich-kafka-opensearch:produce --args="--topic author-updates"
# in JSON mode: echo '{"id":"auth-1","name":"Ursula Le Guin"}' | kcat -P -b localhost:9092 -t author-updates
curl -s 'localhost:9200/books/_search?q=deps:%22Author:auth-1%22&pretty'
```

Each instance keeps its own cache, and the author-updates group splits the partitions between
instances. If you run several instances, give each one a unique author-updates group (or broadcast
updates another way) so that every cache sees every update. Until then, the TTL bounds how long a
stale entry can live.

The two topics race. A books batch that loaded an author before the cache put, and whose bulk request
lands after the `_update_by_query`, writes the old name back, and nothing corrects it until that book
is enriched again. The conflict rerun covers a bulk landing *during* the update, not after it. If that
matters, run the update again once the longest batch time has passed, or key both topics so that a
book and its author's updates go through one consumer in order.

**Tenants.** The cache is keyed by author id alone and shared across tenants: an author loaded for
`acme` is served to every other tenant. That is fine here because an author is the same for everyone.
If your backend answers differently per `x-tenant`, keep one cache per tenant (a cache name per
tenant) or put the tenant in the key, or one tenant will see another's data.

## Configuration

| Property | Default | Meaning |
| --- | --- | --- |
| `sample.kafka.bootstrap-servers` | `localhost:9092` | Kafka brokers |
| `sample.kafka.group-id` | `book-enricher` | Books consumer group (author updates use `<group-id>-authors`) |
| `sample.kafka.format` | `protobuf` | Value format of `books` and `author-updates`: `protobuf` (serialized `Book` / `Author`) or `json` |
| `sample.kafka.books-topic` / `author-updates-topic` / `dlq-topic` | `books` / `author-updates` / `books-dlq` | Topics |
| `sample.kafka.max-poll-records` | `500` | Batch size, which is the size of one enrich call and one bulk request |
| `sample.kafka.enrich-timeout` | `30s` | How long one batch's enrichment may take. Keep it above `shiguchi.graphql.data-loader.timeout` (10s) times the join depth and well under Kafka's `max.poll.interval.ms` (5 min) |
| `sample.opensearch.url` / `index` | `http://localhost:9200` / `books` | Where documents go (`DocumentSink`, over `java.net.http`) |
| `shiguchi.graphql.data-loader.cache.Author.ttl` / `max-size` | `10m` / `10000` | Author cache |

Swapping in another store means replacing the `DocumentSink` bean.

## Tests

`./gradlew -p samples sample-enrich-kafka-opensearch:test` needs no Docker. The tests run the real
Spring context with the gRPC backend on a random port, drive the loops with Kafka's `MockConsumer` and
`MockProducer`, and use a fake sink. They check that a batch makes one `GetAuthors` call for its
distinct authors and a repeated batch makes none. They check that only the permanently failing
records reach the DLQ, that a transient (`down-`) failure retries the batch with nothing dead-lettered
or committed, that a document the sink rejects is dead-lettered while the batch commits, and that
offsets are committed after the bulk succeeds and never when it throws. They also check that an
author update refreshes the cache and sends `updateByQuery` on `Author:<id>`, and that an update for
an author never loaded is served from the cache with no `GetAuthors` call. These run on protobuf
records; protobuf-specific tests check that a value that does not decode is dead-lettered with its
original bytes and that a `Book` with no `author_id` is indexed with `author` null and no backend
call. JSON-mode tests cover a batch of maps (one malformed record dead-lettered) and a JSON author
update.
`OpenSearchDocumentSinkTest` checks the HTTP requests against a JDK HTTP server: per-item retries,
409s, permanent rejections, a request that keeps failing, the refresh sent before an update by
query, and the update-by-query conflict rerun and failure checks.

`./gradlew -p samples sample-enrich-kafka-opensearch:integrationTest` runs the application against a
real Kafka and a real OpenSearch in containers (Testcontainers, the images of `docker-compose.yml`),
in both formats: books indexed with their author, a book with no author, a permanently failing author
and an undecodable value dead-lettered with their original bytes and headers, and an author update
rewriting a document indexed before it. It needs Docker or Podman (CONTRIBUTING.md, "Integration
tests") and is not part of `check` or `build`; on CI it runs on demand (the *Integration tests*
workflow, or the `run-integration` label on a PR). The first run pulls about 1 GB of images.
