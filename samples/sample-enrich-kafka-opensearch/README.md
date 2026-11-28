# sample-enrich-kafka-opensearch

A headless Spring Boot app that reads books from Kafka, adds each book's author through Shiguchi's
programmatic enrichment, and indexes the results in OpenSearch. When an author changes, it rewrites
the documents built from that author. It runs with no HTTP server (`web-application-type: none`).

Each poll of the `books` topic goes through these steps:

1. Read a batch of JSON records like `{"id":"book-1","title":"...","authorId":"auth-1"}`.
2. Enrich the whole batch with one `Enricher.enrich(plan, books, metadata)` call. The DataLoader
   collects the distinct author ids into **one** `Library/GetAuthors` gRPC call. Authors already in
   the cache (`shiguchi.graphql.data-loader.cache.Author`, 10 minute TTL) are not requested at all.
   The Kafka header `tenant` goes to the backend as the gRPC metadata `x-tenant`.
3. Write every enriched book in **one** OpenSearch `_bulk` request. Each document carries a `deps`
   field listing the entities it was built from, such as `Author:auth-1`.
4. Send the records that failed to `books-dlq`.
5. Commit the offsets, but only once the bulk request and the dead letters have succeeded. If either
   fails, nothing is committed: the consumer goes back to the start of the batch and tries again
   (at-least-once delivery).

The plan is built once, at startup (`EnrichmentConfig`):

```java
enricher.plan("Book")
        .include("id", "title")
        .join("author", a -> a.include("id", "name"))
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

Produce a few books with a `tenant` header. With kcat:

```bash
echo '{"id":"book-1","title":"The Dispossessed","authorId":"auth-1"}' | kcat -P -b localhost:9092 -t books -H tenant=acme
echo '{"id":"book-2","title":"Kindred","authorId":"auth-2"}'          | kcat -P -b localhost:9092 -t books -H tenant=acme
echo '{"id":"book-3","title":"Exhalation","authorId":"auth-3"}'       | kcat -P -b localhost:9092 -t books -H tenant=acme
```

Or with the console producer inside the Kafka container:

```bash
docker compose -f samples/sample-enrich-kafka-opensearch/docker-compose.yml exec kafka \
  /opt/kafka/bin/kafka-console-producer.sh --bootstrap-server localhost:9092 --topic books \
  --property parse.headers=true --property headers.delimiter='|'
# then type lines like:
tenant:acme|{"id":"book-1","title":"The Dispossessed","authorId":"auth-1"}
```

The log shows a single `GetAuthors [auth-1, auth-2, auth-3] (tenant acme)`. If you produce the same
books again, no call is logged, because the authors come from the cache. To see the documents:

```bash
curl -s 'localhost:9200/books/_search?pretty'
```

## Input and output

A record on `books`, with header `tenant: acme`:

```json
{"id": "book-1", "title": "The Dispossessed", "authorId": "auth-1"}
```

The document indexed under `books/_doc/book-1`:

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
an error, as in GraphQL.

## Dead letters

A record goes to `books-dlq` unchanged when its enrichment fails or when it is not a JSON object with
a string `id`. It keeps its key, value and original headers, and gets two more headers:

- `dlq-error`: what failed, for example `Book.author key=broken-7: UNAVAILABLE: author store unavailable for broken-7`
- `dlq-source`: where the record came from, as `books-<partition>@<offset>`

The rest of the batch is still indexed. The demo backend fails every author id that starts with
`broken-`, so this record goes to the DLQ:

```bash
echo '{"id":"book-9","title":"Lost","authorId":"broken-7"}' | kcat -P -b localhost:9092 -t books -H tenant=acme
kcat -C -b localhost:9092 -t books-dlq -f 'headers: %h\nvalue:   %s\n' -e
```

Keep in mind that a failed backend call fails every author id in that call. A failed load is not
cached, so the next batch asks for it again.

## Author updates

The `author-updates` topic carries changed authors as `{"id":"auth-1","name":"..."}`. Its consumer
uses a group of its own, so it does not depend on how far the books consumer has got. For each
update it:

1. Calls `DataLoaderCaches.put("Author", id, author)`. The next books batch uses the new name with no
   backend call.
2. Sends one `_update_by_query` that rewrites `author.name` in every document whose `deps` contains
   `Author:<id>`, with a painless script and the new name as a parameter.
3. Commits the offset once both steps have succeeded.

```bash
echo '{"id":"auth-1","name":"Ursula Le Guin"}' | kcat -P -b localhost:9092 -t author-updates
curl -s 'localhost:9200/books/_search?q=deps:%22Author:auth-1%22&pretty'
```

Each instance keeps its own cache, and the author-updates group splits the partitions between
instances. If you run several instances, give each one a unique author-updates group (or broadcast
updates another way) so that every cache sees every update. Until then, the TTL bounds how long a
stale entry can live. The cache is shared across tenants.

## Configuration

| Property | Default | Meaning |
| --- | --- | --- |
| `sample.kafka.bootstrap-servers` | `localhost:9092` | Kafka brokers |
| `sample.kafka.group-id` | `book-enricher` | Books consumer group (author updates use `<group-id>-authors`) |
| `sample.kafka.books-topic` / `author-updates-topic` / `dlq-topic` | `books` / `author-updates` / `books-dlq` | Topics |
| `sample.kafka.max-poll-records` | `500` | Batch size, which is the size of one enrich call and one bulk request |
| `sample.kafka.enrich-timeout` | `2m` | How long one batch's enrichment may take |
| `sample.opensearch.url` / `index` | `http://localhost:9200` / `books` | Where documents go (`DocumentSink`, over `java.net.http`) |
| `shiguchi.graphql.data-loader.cache.Author.ttl` / `max-size` | `10m` / `10000` | Author cache |

Swapping in another store means replacing the `DocumentSink` bean.

## Tests

`./gradlew -p samples sample-enrich-kafka-opensearch:test` needs no Docker. The tests run the real
Spring context with the gRPC backend on a random port, drive the loops with Kafka's `MockConsumer` and
`MockProducer`, and use a fake sink. They check that a batch makes one `GetAuthors` call for its
distinct authors and a repeated batch makes none. They check that only the failing records reach the
DLQ, and that offsets are committed after the bulk succeeds and never when it throws. They also check
that an author update refreshes the cache and sends `updateByQuery` on `Author:<id>`.
`OpenSearchDocumentSinkTest` checks the HTTP requests against a JDK HTTP server.
