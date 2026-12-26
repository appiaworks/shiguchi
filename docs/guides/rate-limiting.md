# Rate limiting

Two limiters, for two different surfaces:

| Surface | Property prefix | Scope | Backend |
| --- | --- | --- | --- |
| REST and GraphQL (inbound HTTP) | `shiguchi.rate-limit` | per caller: principal or client IP | in memory or Redis |
| Pass-through gRPC proxy | `shiguchi.grpc.rate-limit` | per method, all callers together | in memory |

This page is about the first. The proxy limiter is a single `requests-per-second` bucket per
method and is described with the proxy in [configuration.md](../reference/configuration.md).

## What it does

Every limited request costs one token from the caller's bucket. A bucket holds
`burst-capacity` tokens and refills at `replenish-rate` tokens per second, so a caller can
send a burst of `burst-capacity` requests at once and then `replenish-rate` per second
sustained. A request that finds the bucket empty is refused with HTTP 429 and the gateway's
usual error body (`RESOURCE_EXHAUSTED`) through the [error renderer](error-handling.md),
`Retry-After` in whole seconds, and it never reaches a backend. Every limited response,
allowed or not, carries:

| Header | Value |
| --- | --- |
| `X-RateLimit-Limit` | `burst-capacity` |
| `X-RateLimit-Remaining` | tokens left after this request |
| `X-RateLimit-Replenish-Rate` | `replenish-rate` |
| `X-RateLimit-Burst-Capacity` | `burst-capacity` |

Set `include-headers: false` to send only `Retry-After` on refusals.

```yaml
shiguchi:
  rate-limit:
    enabled: true
    replenish-rate: 100      # tokens per second
    burst-capacity: 200      # bucket size
    key: PRINCIPAL_OR_IP
```

Outcomes are counted in `gateway.ratelimit.requests{outcome=allowed|rejected}` and each
refusal is logged at DEBUG on `dev.appiaworks.shiguchi.ratelimit` with the caller's key.

## Who is limited: the key

| `key` | Bucket per |
| --- | --- |
| `PRINCIPAL_OR_IP` (default) | the authenticated principal's name (`user:<name>`) when there is one, else the client IP (`ip:<address>`) |
| `PRINCIPAL` | the principal only; anonymous requests are not limited at all |
| `IP` | the client IP only |

The client IP is the socket peer by default. Behind a reverse proxy or load balancer that
appends to `X-Forwarded-For`, set `client-ip-header: X-Forwarded-For` and `trusted-proxies` to
the number of proxies in front of the gateway (default `1`): the client is the entry that many
places from the **right**, so entries the caller wrote itself on the left are ignored. Only set
the header when every request comes through such a proxy: a caller who can reach the gateway
directly can otherwise pick any bucket by sending it. Before 1.2 the header was on by default
and its leftmost value was used, which a caller could forge.

To key on anything else (an API key, a tenant claim, a header) define a bean:

```java
@Bean
RateLimitKeyResolver apiKeyResolver() {
    return exchange -> Mono.justOrEmpty(exchange.getRequest().getHeaders().getFirst("X-Api-Key"))
            .map(k -> "key:" + k);
}
```

An empty `Mono` means "do not limit this request".

## Which requests are limited: the paths

With no `paths`, the limiter applies to every transcoded REST route, every `REST_DOWNSTREAM`
route and the GraphQL endpoint (`spring.graphql.http.path`). Swagger UI, the console and
anything else the gateway did not register are not limited, and the actuator base path
never is. `paths` replaces that with Ant patterns; `exclude-paths` always wins:

```yaml
shiguchi:
  rate-limit:
    paths: ["/v1/**", "/graphql"]
    exclude-paths: ["/v1/public/**"]
```

The filter runs after Spring Security (so the principal is known and an unauthenticated
request on an `AUTHENTICATED` surface is answered 401 before it costs a token) and before
routing, validation and authorization.

## Backends

### `MEMORY` (default)

Buckets live in a Caffeine cache inside the gateway process; an idle bucket is dropped once
it would have refilled anyway. Zero setup, exact, and per instance: three gateway replicas
each let a caller through `burst-capacity` times.

### `REDIS`

The same bucket kept in Redis and updated atomically by a Lua script, so every gateway
instance counts a caller against one bucket. Needs `spring-boot-starter-data-redis-reactive`
on the classpath and the standard `spring.data.redis.*` connection settings; the gateway uses
Boot's `ReactiveStringRedisTemplate`.

```yaml
shiguchi:
  rate-limit:
    backend: REDIS
    redis:
      key-prefix: "shiguchi:rate-limit:"   # keys: <prefix><caller>.tokens and .timestamp
      fail-open: true
spring:
  data:
    redis:
      host: redis
      port: 6379
```

One round trip to Redis per limited request. `fail-open: true` (default) lets a request
through when Redis cannot be reached and logs a warning ([limited](../operations/observability.md#repeated-warnings) to 10 a minute); `fail-open: false` refuses with 429
instead. Keys expire on their own once a caller has been quiet long enough to have a full
bucket again, so a stopped gateway leaves nothing behind. Both limiters serve every gateway
version the same way, so mixing versions behind one Redis is fine.

Startup fails with a plain message when `backend: REDIS` is set without Spring Data Redis on
the classpath or without a template bean.

### Your own

A `RateLimiter` bean replaces either. It gets the key and the requested token count and
answers a `Decision` (allowed, tokens remaining, seconds to wait), so a per-plan limit, a
sliding window or a call to an external quota service all fit.

## Rules: per method, tag, principal or claim

`shiguchi.rate-limit.rules[]` adds limits that depend on what is being called. Rules run as a
`GatewayPolicy` after the authorizer, on every surface (REST, gRPC-Web, GraphQL), so a rule can
limit a method or a tag the global limiter cannot tell apart. They are independent of
`shiguchi.rate-limit.enabled`: use the global limiter, rules, or both. With no rules there is no
policy bean and nothing changes.

Rules also count [nested GraphQL loads](security.md#nested-graphql-loads) against the route that serves the
loader: one call per batch, or one per key for a REST loader with `batch-endpoint: false` and for a route
with `authz` rules. A query that reaches a limited method through a relationship takes its tokens, so size
the burst for that.

```yaml
shiguchi:
  rate-limit:
    client-ip-header: X-Forwarded-For
    rules:
      - id: orders-writes
        match: acme.Orders/*        # glob on <package.Service>/<Method>
        key: principal              # principal | ip | claim:<name>
        replenish-rate: 2
        burst-capacity: 10
      - id: expensive
        tag: expensive              # exact route tag, see (shiguchi.method).tags
        key: claim:tenant
        replenish-rate: 0.5
        burst-capacity: 5
        cost: 5                     # one call takes 5 tokens
```

- `match` and `tag`: a rule needs at least one. With both, both must fit. `*` matches any run of
  characters and `?` one, on the full method name (`acme.Orders/PlaceOrder`).
- `key`: `principal` (default) is the authenticated caller, falling back to the client IP when
  anonymous. `ip` is the client entry of `client-ip-header` (counted from the right, see `trusted-proxies`); a request without it shares one
  `ip:unknown` bucket, because a policy does not see the socket peer, so set the header at your
  trusted proxy. `claim:<name>` uses a claim of the caller's JWT (several users of a tenant share
  a bucket) and falls back to the principal, then the IP, when the claim is absent.
- `replenish-rate` and `burst-capacity` are per rule and default to the global values; `cost`
  (default 1) is the tokens one call takes and must not exceed the burst.
- **All matching rules apply and the strictest denies.** Each matching rule charges its own
  bucket (keys are namespaced per rule id); if one or more refuse, the call is answered 429
  `RESOURCE_EXHAUSTED` with `Retry-After` set to the longest wait. Buckets of rules that allowed
  are still charged for that call.
- `id` defaults to `rule-<index>` and must be unique. A rule with neither `match` nor `tag`, a bad
  `key`, or a `cost` above the burst stops startup.
- Backend: `MEMORY` keeps one bucket set per instance; `REDIS` shares them, one key prefix per
  rule. If Redis is unreachable the rules follow `redis.fail-open` (default `true`: allow;
  `false`: answer 429 with a 1 s `Retry-After`).
- If a rule's limiter itself errors (a custom `RuleLimiterFactory` whose limiter throws or fails
  its `Mono`), `rules-on-backend-error` decides: `ALLOW` (default, fail open) lets the call
  through and logs a warning; `DENY` (fail closed) answers 429 with `Retry-After: 1`, the same
  outcome as `redis.fail-open: false`.
- Each rule builds its own limiter with its own rate, so a custom `RateLimiter` bean (which has
  one fixed rate) does not back rules. Supply a `RuleLimiterFactory` bean to change that.

## Properties

| Property | Default | Meaning |
| --- | --- | --- |
| `shiguchi.rate-limit.enabled` | `false` | Turn the inbound limiter on |
| `shiguchi.rate-limit.backend` | `MEMORY` | `MEMORY` or `REDIS` |
| `shiguchi.rate-limit.replenish-rate` | `100` | Tokens added per second (decimal allowed: `0.5`) |
| `shiguchi.rate-limit.burst-capacity` | `200` | Bucket size; the largest burst a quiet caller can send |
| `shiguchi.rate-limit.requested-tokens` | `1` | Tokens one request costs |
| `shiguchi.rate-limit.key` | `PRINCIPAL_OR_IP` | `PRINCIPAL_OR_IP`, `PRINCIPAL`, `IP` |
| `shiguchi.rate-limit.client-ip-header` | empty | Header that carries the client IP behind a trusted proxy (`X-Forwarded-For`); empty = socket peer only |
| `shiguchi.rate-limit.trusted-proxies` | `1` | Proxies in front of the gateway that append to that header; the client is the entry this many places from the right |
| `shiguchi.rate-limit.paths` | `[]` | Ant patterns to limit; empty = every gateway route and the GraphQL endpoint |
| `shiguchi.rate-limit.exclude-paths` | `[]` | Ant patterns never limited (actuator is always excluded) |
| `shiguchi.rate-limit.include-headers` | `true` | Send the `X-RateLimit-*` headers |
| `shiguchi.rate-limit.redis.key-prefix` | `shiguchi:rate-limit:` | Prefix of the Redis keys |
| `shiguchi.rate-limit.redis.fail-open` | `true` | Allow (true) or refuse (false) when Redis is unreachable |
| `shiguchi.rate-limit.rules-on-backend-error` | `ALLOW` | `ALLOW` (fail open) or `DENY` (429, `Retry-After: 1`) when a rule's limiter errors |
| `shiguchi.rate-limit.rules[].id` | `rule-<index>` | Unique rule id; names the rule's buckets |
| `shiguchi.rate-limit.rules[].match` / `tag` | none | Method glob on `<Service>/<Method>` and/or exact route tag; at least one |
| `shiguchi.rate-limit.rules[].key` | `principal` | `principal`, `ip` or `claim:<name>` |
| `shiguchi.rate-limit.rules[].replenish-rate` / `burst-capacity` / `cost` | global values / `1` | Per-rule limit and tokens per call |

`replenish-rate` must be positive, `burst-capacity` at least 1 and `requested-tokens`
between 1 and `burst-capacity`; anything else stops startup with Boot's failure report.

The [sample-rate-limited-gateway](../../samples/sample-rate-limited-gateway) sample runs both
backends with limits small enough to hit from a shell loop.
