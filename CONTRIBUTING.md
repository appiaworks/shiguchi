# Contributing to Shiguchi

Thanks for your interest in contributing. This guide covers building, testing, and
submitting changes.

## Prerequisites

- **JDK 25** (Temurin recommended; CI builds on 25). The build compiles with `--release 21`, so the artifacts run on Java 21 and any use of a newer JDK API fails the build.
- **Node 22+** — only needed if you change the gRPC UI frontend (jsdom 30 needs it).
- No global Gradle install required — use the bundled wrapper (`./gradlew`).

## Project layout

It is a single multi-module Gradle build. Highlights:

- `shiguchi-core` — dynamic serde, descriptor cache, routing, reflection client.
- `protobuf-java-extras` — the proto JSON serde and type converters, plain Java (no Spring, no gRPC); core builds on it.
- `protoc-gen-java-extras` / `protoc-gen-java-extras-gradle-plugin` — protoc plugin adding Java-typed accessors to generated classes, and the Gradle plugin that wires it. Nothing in the gateway depends on them.
- `shiguchi-rest` / `-graphql` / `-openapi` / `-grpc-proxy` / `-validation` — surfaces.
- `shiguchi-ui` (+ `shiguchi-ui-frontend`) — embedded web console.
- `spring-boot4/*` — auto-config + starters for Spring Boot 4.
- `samples/*` — runnable example apps.
- `shiguchi-benchmarks` — JMH performance suite.

Module names map to grouped directories in `settings.gradle.kts`.

## Build & test

```bash
./gradlew build              # compile + run all tests
./gradlew :module:test       # test one module, e.g. :shiguchi-core:test
./gradlew :shiguchi-benchmarks:jmh   # run benchmarks
```

Changing an extension point? `./gradlew build` also runs the API compatibility gate, which
compares every published module against the last release and fails on a change that would break
an application implementing one of the `@ApiStatus(STABLE)` types. Grow an SPI with a `default`
method rather than an abstract one; the reasoning and the escape hatches are in
[docs/operations/api-compatibility.md](docs/operations/api-compatibility.md).

A change on the request path (serde, dispatch, merge, routing) should be benchmarked:
run the JMH suite locally, or dispatch the *Benchmarks* workflow on the branch from the
Actions tab so it is compared against the stored baseline, and quote the numbers in the PR
(see `shiguchi-benchmarks/README.md`, section CI). The suite is not wired to any
automatic trigger — a run is 20-30 hosted-runner minutes.

### Dependency verification

Every third-party artifact the root build resolves (libraries, plugins, the Spotless formatter, the
API-baseline jars from Maven Central) is checked against a SHA-256 in
`gradle/verification-metadata.xml`; `buildSrc` has its own file in `buildSrc/gradle/`, and the
`samples/` build (a separate Gradle build) has `samples/gradle/verification-metadata.xml`. A changed
or unlisted artifact fails the build with "Dependency verification failed". Checksums only:
signature verification is off, because many artifacts are unsigned. The samples file trusts this
project's own `io.github.appiaworks` artifacts instead of pinning them (they resolve from `~/.m2`
and change on every build). The Maven sample is not covered.

When you add or bump a dependency, regenerate the file. On a Renovate PR the *Renovate
verification* workflow does it for the root and `buildSrc` files and pushes a commit (Linux
entries only; the osx/aarch64 and Node entries below stay manual). The samples file is always by
hand:

```bash
# Root build. The init script resolves every configuration, so test and tool classpaths are
# covered, not only what `build` touches.
./gradlew -I scripts/resolve-all.init.gradle.kts --write-verification-metadata sha256 resolveAll build -x test
# buildSrc
(cd buildSrc && ../gradlew -I ../scripts/resolve-all.init.gradle.kts --write-verification-metadata sha256 resolveAll build)
# samples: needs this checkout published first, under a version of its own (see "Integration
# tests"). Generate from an EMPTY Gradle user home: Gradle only checksums what it downloads, so a
# warm cache leaves out the .pom files CI's cold cache then fails on.
./gradlew publishToMavenLocal -PnexusVersion=0.0.0-local
GRADLE_USER_HOME="$(mktemp -d)" ./gradlew -p samples -I ../scripts/resolve-all.init.gradle.kts \
  --write-verification-metadata sha256 resolveAll build -x integrationTest -PgatewayVersion=0.0.0-local
```

Review the diff before committing: new entries should be the artifacts you meant to add, and a
changed hash for a version already listed is a red flag, not a routine update. Moving `apiBaseline`
adds the new baseline jars.

Gradle only checksums what the machine you generate on downloads, so the per-platform binaries of
other operating systems are missing: `protoc` and `protoc-gen-grpc-java` (`.exe` files for linux and
osx, x86_64 and aarch_64) and the Node.js distribution (`org.nodejs:node`, linux and darwin, x64 and
arm64). They are listed with the origin "Computed from the published artifact"; when the
protobuf, gRPC or Node version moves, download the same files from Maven Central and
nodejs.org, compute their `sha256`, and add them next to the entry Gradle generated for your own
platform. CI runs on Linux, so a missing linux entry shows up there as a failed verification.

### Integration tests

Tests that need real infrastructure (Kafka, OpenSearch, OPA or OpenFGA in containers, through
Testcontainers) live in `integrationTest` suites, outside `check`, so `./gradlew build` and CI's
`Build & Test` never need Docker. The samples suites are in `samples/sample-enrich-kafka-opensearch`
(the pipeline against Kafka and OpenSearch), `samples/sample-opa-authz` (the authorizer against the
sample's policy on OPA) and `samples/sample-openfga-authz` (the authorizer against OpenFGA, set up as
its README does). Samples build
against published artifacts, so publish this checkout first, under a version of its own so a
released version in `~/.m2` is not overwritten:

```bash
./gradlew publishToMavenLocal -PnexusVersion=0.0.0-local
./gradlew -p samples integrationTest -PgatewayVersion=0.0.0-local
```

Use `-PnexusVersion`, never `-Pversion`. Delete `~/.m2/repository/io/github/appiaworks/*/0.0.0-local`
when you are done.

With Docker running, nothing else is needed. With Podman, Testcontainers needs to find the
socket. On Windows (a rootful `podman machine`):

```bash
export DOCKER_HOST=npipe:////./pipe/podman-machine-default   # Git Bash
$env:DOCKER_HOST = "npipe:////./pipe/podman-machine-default" # PowerShell
```

On Linux, enable the rootless socket and point at it:

```bash
systemctl --user enable --now podman.socket
export DOCKER_HOST=unix://$XDG_RUNTIME_DIR/podman/podman.sock
```

On macOS, `podman machine start` prints the socket path to set as `DOCKER_HOST`. Give the machine
at least 2 GB of memory (each container's heap is capped at 512 MB). Without a reachable container
engine the task fails rather than skipping, so a green run always means the tests ran.

The libraries' Redis and Postgres tests run twice. `test` runs them on embedded servers, so the normal
build needs no Docker: embedded-redis (Redis 5 on Windows, 6.x elsewhere) and embedded Postgres 18
(zonky). The container tasks run the same classes against official images. These are root modules,
so nothing has to be published first:

- `redisIntegrationTest`: classes tagged `redis` (in `shiguchi-core`, `-rest`, `-graphql`, `-bff`,
  `-cursus` and the BFF and Cursus starters), on `-PredisImage` (default `redis:8.2`, where the client
  speaks RESP3).
- `postgresIntegrationTest`: classes tagged `postgres` (in `shiguchi-bff`, `-cursus` and the two
  starters), on `-PpostgresImage` (default `postgres:15`, the oldest major the Postgres community
  still supports).
- `integrationTest` runs both.

```bash
./gradlew integrationTest                                     # redis:8.2 and postgres:15
./gradlew redisIntegrationTest -PredisImage=valkey/valkey:8.1
./gradlew postgresIntegrationTest -PpostgresImage=postgres:18
./gradlew :shiguchi-cursus:postgresIntegrationTest            # one module
```

A test reaches its server through `TestRedis` (`test-support/redis/java`) or `TestPostgres`
(`test-support/postgres/java`), which the root build adds to those modules' test sources. Connect to
their `host()` and `port()`, never a fixed `localhost`. `TestPostgres` is one server per test JVM, so
each Postgres test class uses tables of its own.

On CI they run on demand: the samples suite, the Redis tests on `redis:8.2` and `valkey/valkey:8.1`,
and the Postgres tests on `postgres:15` and `postgres:18`. Dispatch the *Integration tests* workflow
from the Actions tab, or add the `run-integration` label to a PR.

Rebuild the UI frontend (bundled into `shiguchi-ui` static resources):

```bash
cd shiguchi-ui-frontend && npm ci && npm run build
```

Run a sample locally:

```bash
./gradlew :samples:sample-full:bootRun
```

## Documentation site

`docs/` is also a MkDocs site (`mkdocs.yml`; the sidebar is its `nav`). Preview it with
`pip install -r .github/docs-requirements.txt && mkdocs serve`. CI builds it in strict mode, so a
broken link or anchor, or a page missing from `nav`, fails the `Docs site` check. Add a new page to
`nav`. Links to files outside `docs/` (`../SECURITY.md`) are fine: the site points them at GitHub.

The GraphiQL and Swagger UI screenshots are scripted: see
[docs/screenshots/README.md](docs/screenshots/README.md) to regenerate them from
`samples/sample-jpa-backend`.

## Coding conventions

- **Tests are required** for behavioral changes. Use JUnit 5 with **BDD-style** method
  naming (`GIVEN_…_WHEN_…_SHOULD_…`) and `@DisplayName` describing the scenario in plain
  English. Test behavior, not implementation details. Put non-trivial fixtures under
  `src/test/resources` rather than inlining large literals.
- **A new extension point** — an interface applications implement — should carry
  `@ApiStatus`. Start it `EXPERIMENTAL` unless the shape is already settled; promoting it later
  is free, while breaking a `STABLE` type is not.
- Match the style of the surrounding code (naming, comment density, formatting).
- Keep changes focused — one logical change per PR.

## Submitting a pull request

1. Fork and branch from `main` (e.g. `feat/…`, `fix/…`, `chore/…`).
2. Make your change with tests; run `./gradlew build` locally — it must pass.
3. Use [Conventional Commits](https://www.conventionalcommits.org/) for commit messages
   (`feat:`, `fix:`, `docs:`, `chore:`, …).
4. Open a PR against `main`. CI runs the full build (with test annotations on the Files tab), Helm
   lint and a template smoke test, a sample smoke test that boots a sample against the libraries your
   branch builds and calls it over HTTP, and — only when you touched `shiguchi-ui-frontend/` — a
   `npm ci && npm run build` type-check of the console. A PR that only changes Markdown or `docs/`
   skips the Gradle build. Coverage is measured, never enforced: `./gradlew build -Pcoverage` writes
   a JaCoCo report under each module's `build/reports/jacoco/`, and a CI dispatch with the coverage
   input uploads one.
5. Note any security-relevant impact in the PR description (see [SECURITY.md](SECURITY.md)).

## Reporting bugs & security issues

- Functional bugs: open a GitHub issue with reproduction steps and versions.
- Security vulnerabilities: **do not** open a public issue — follow [SECURITY.md](SECURITY.md).

## License

By contributing you agree your contributions are licensed under the
[Apache License 2.0](LICENSE).
