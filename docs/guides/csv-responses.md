# CSV responses

!!! warning "Experimental"
    CSV output (`ProtoCsv`, `CsvRestBodyCodec`) is `EXPERIMENTAL` since 1.1.0: the column layout may still change.

A REST caller that sends `Accept: text/csv` gets the response flattened to CSV: one header line, then one line per row. It works on unary routes and on server-streaming routes, with no change to the proto or the backend.

## Enable it

CSV is off by default. Registering any response codec turns on `Accept` negotiation, so a caller asking for a media type nobody serves gets `406`. Enabling CSV opts the gateway into that.

```yaml
shiguchi:
  rest:
    csv:
      enabled: true
```

```bash
curl -H 'Accept: text/csv' 'http://localhost:8080/v1/orders'
```

### Sample response

For a `ListOrdersResponse` whose `orders` field holds `Order` messages with a nested `customer` and a repeated `tags` field:

```http
GET /v1/orders HTTP/1.1
Accept: text/csv
```

```http
HTTP/1.1 200 OK
Content-Type: text/csv

id,status,customer.name,customer.address.city,tags,createTime
1001,SHIPPED,Ada Lovelace,London,gift|priority,2026-12-01T09:30:00Z
1002,PENDING,"Hopper, Grace",New York,,2026-12-02T14:05:12Z
1003,CANCELLED,Alan Turing,Wilmslow,express,2026-12-03T08:00:00Z
```

Each order is one row, the nested `customer` is flattened into dotted columns, the repeated `tags` are joined with <code>&#124;</code>, and the cell with a comma is quoted. With `?fields=id,customer.name` the same call returns only those two columns, in that order:

```csv
id,customer.name
1001,Ada Lovelace
1002,"Hopper, Grace"
1003,Alan Turing
```

## How a message becomes rows

| Proto shape | CSV |
|---|---|
| Scalar, enum, `Timestamp`, `Duration`, `FieldMask`, wrappers | one column, named by the JSON name |
| Singular message | flattened into dotted columns (`customer.address.city`), up to depth 5 |
| Repeated scalar | one column, values joined with <code>&#124;</code> |
| One repeated message field | the response expands to one row per element (an empty list still gives one row, with blank cells) |
| `map`, `Struct`, `Value`, `ListValue`, `Any`, `Empty`, a second repeated message | left out of the default columns |

A **list response** is one whose lowest-numbered field is the only repeated message field (the AIP-132 `List*Response` shape). Its elements become the rows and the other fields are dropped. For any other repeated message field, the response itself is one row per element, with the parent's scalars repeated on each line.

Output follows RFC 4180: comma separators, `CRLF` line ends, quotes around cells that contain a comma, quote or line break.

### Formula guard

A string cell that starts with `=`, `+`, `-`, `@`, tab or carriage return is prefixed with `'`, so a spreadsheet does not run it as a formula. Numbers and timestamps are never touched. Turn it off with `shiguchi.rest.csv.formula-guard=false`.

## Choose the columns: the mask

The `fields` convention parameter you may already use for projection (`?fields=` or the `X-Fields` header) picks and orders the columns:

```bash
curl -H 'Accept: text/csv' 'http://localhost:8080/v1/orders?fields=id,customer.name,lines.sku'
```

- Paths use the proto name or the JSON name, dotted for nested fields.
- Output order follows the mask.
- Naming a message selects every leaf under it.
- A leading prefix of the rows field is accepted (`items.id` and `id` mean the same on a list response).
- A path that matches nothing, or a mask that names a second repeated message field, answers `400 INVALID_ARGUMENT`.

## Options in the `Accept` header

Options travel as media-type parameters, so no new query parameter is needed (and `reject-unknown-query-parameters` stays happy):

| Parameter | Effect |
|---|---|
| `rows=items` | names the repeated field that holds the rows, when a response has more than one candidate |
| `header=absent` | omits the header line (`present` is the default) |

```bash
curl -H 'Accept: text/csv; rows=items; header=absent' 'http://localhost:8080/v1/orders'
```

An unknown `header` value, or a `rows` value that is not a repeated message field, answers `400`.

## Streaming

On a server-streaming route the response is streamed: the header line first, then one row per message as it arrives. An empty stream still gets the header line.

Once the first row is sent the `200` is committed, and CSV has no place to put an error. So if the backend fails after that, **the transfer aborts** (the connection is cut) rather than ending cleanly: a client that sees a clean end can trust the file is complete. A failure before the first row is an ordinary HTTP error. NDJSON and SSE streams carry errors in the stream; use them when the caller needs an in-band error.

In a stream, each message is a row, so `rows=` is ignored and the header comes from the message type.

## Limits

- Responses only. A `text/csv` request body is refused (`400`).
- On a merge route, CSV is one page: one row per merged record, the header taken from the first source's row type. The next-page token and total count travel on the usual pagination headers. The page is built whole before it is written, so a failure is an ordinary HTTP error, never an aborted transfer.
- A response with two repeated message fields expands only one; the mask cannot name the second.
- `maxResponseBody` applies, per row on a stream.

## Library use

The flattening is in `protobuf-java-extras` as `ProtoCsv`, usable without the gateway:

```java
ProtoCsv csv = ProtoCsv.of(descriptor, ProtoCsv.Options.DEFAULT.withFields(List.of("id", "customer.name")));
byte[] out = csv.write(responseMap);
```

A custom codec can offer the same per-request options and streaming through `RestBodyCodec.encode(map, type, options)` and `RestBodyCodec.streamEncoder(itemType, options)`; both default to the old behaviour, so existing codecs are unaffected.
