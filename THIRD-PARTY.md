# Third-party components

Shiguchi is licensed under the [Apache License 2.0](LICENSE). It stands on the
open source projects listed here — each remains under its own license, reproduced by its
own distribution.

Versions are the ones pinned in [`gradle/libs.versions.toml`](gradle/libs.versions.toml)
and [`shiguchi-ui-frontend/package.json`](shiguchi-ui-frontend/package.json) in the current release.
Licenses come from the POM metadata of the resolved dependencies; where a component is
dual-licensed, the option Shiguchi relies on is named. Starter artifacts resolve the Spring Boot,
springdoc and DGS versions from the Boot BOM; see the compatibility matrix in
[README.md](README.md#compatibility).

## Runtime dependencies (JVM)

| Component | Version | License | Project |
| --- | --- | --- | --- |
| gRPC-Java (`grpc-services`, `grpc-stub`, `grpc-netty`, `grpc-protobuf`, `grpc-inprocess`, `grpc-opentelemetry`) | 1.86.0 | Apache-2.0 | https://github.com/grpc/grpc-java |
| Protocol Buffers Java (`protobuf-java`, `protobuf-java-util`) | 4.36.2 | BSD-3-Clause | https://github.com/protocolbuffers/protobuf |
| Google Common Protos (`proto-google-common-protos`) | 2.82.0 | Apache-2.0 | https://github.com/googleapis/googleapis |
| Spring Boot | 4.2.x | Apache-2.0 | https://github.com/spring-projects/spring-boot |
| Spring Cloud Gateway | 5.1.x | Apache-2.0 | https://github.com/spring-cloud/spring-cloud-gateway |
| Spring Cloud release train (optional Eureka / Consul discovery) | 2026.0.0 | Apache-2.0 | https://github.com/spring-cloud |
| Spring Security / OAuth2 Resource Server | via Boot BOM | Apache-2.0 | https://github.com/spring-projects/spring-security |
| Nimbus JOSE + JWT | via Spring Security | Apache-2.0 | https://bitbucket.org/connect2id/nimbus-jose-jwt |
| Bouncy Castle (`bcprov`) | via Nimbus | Bouncy Castle Licence (MIT-style) | https://www.bouncycastle.org |
| Project Reactor | via Boot BOM | Apache-2.0 | https://github.com/reactor/reactor-core |
| Reactive Streams | via Reactor | MIT | https://github.com/reactive-streams/reactive-streams-jvm |
| Netflix DGS Framework | 12.2.0 | Apache-2.0 | https://github.com/Netflix/dgs-framework |
| GraphQL Java | via DGS BOM | MIT | https://github.com/graphql-java/graphql-java |
| springdoc-openapi | 3.2.1 | Apache-2.0 | https://github.com/springdoc/springdoc-openapi |
| Swagger UI (webjar bundled by springdoc) | via springdoc | Apache-2.0 | https://github.com/swagger-api/swagger-ui |
| Caffeine | 3.3.1 | Apache-2.0 | https://github.com/ben-manes/caffeine |
| Apache Avro (`avro`, `shiguchi-avro` only) | 1.12.2 | Apache-2.0 | https://github.com/apache/avro |
| Apache Commons Compress | via Avro | Apache-2.0 | https://commons.apache.org/proper/commons-compress |
| Jackson 2 and 3 (`com.fasterxml.jackson`, `tools.jackson`) | via Boot BOM | Apache-2.0 | https://github.com/FasterXML/jackson |
| protovalidate-java | 1.3.1 | Apache-2.0 | https://github.com/bufbuild/protovalidate-java |
| CEL-Java (`dev.cel`) | via protovalidate | Apache-2.0 | https://github.com/google/cel-java |
| RE2/J | via protovalidate | BSD-3-Clause ("Go License") | https://github.com/google/re2j |
| ClassGraph | 6.0.3 | MIT | https://github.com/classgraph/classgraph |
| Guava | via gRPC/protobuf | Apache-2.0 | https://github.com/google/guava |
| Micrometer / Micrometer Tracing | via Boot BOM | Apache-2.0 | https://github.com/micrometer-metrics/micrometer |
| HdrHistogram | via Micrometer | CC0-1.0 OR BSD-2-Clause | https://github.com/HdrHistogram/HdrHistogram |
| OpenTelemetry Java | via Boot BOM | Apache-2.0 | https://github.com/open-telemetry/opentelemetry-java |
| Netty | via gRPC / Reactor | Apache-2.0 | https://github.com/netty/netty |
| R2DBC SPI / pool / PostgreSQL driver (`shiguchi-cursus` Postgres engine) | via Boot BOM | Apache-2.0 | https://r2dbc.io |
| picocli (`shiguchi-cursus-cli`) | 4.7.7 | Apache-2.0 | https://github.com/remkop/picocli |
| Kotlin reflection (`kotlin-reflect`) | via Boot BOM | Apache-2.0 | https://github.com/JetBrains/kotlin |
| SLF4J | via Boot BOM | MIT | https://www.slf4j.org |
| Logback (Spring Boot's default logging backend) | via Boot BOM | EPL-2.0 OR LGPL-2.1-only | https://logback.qos.ch |
| Jakarta Annotations | via Boot BOM | EPL-2.0 OR GPL-2.0-with-classpath-exception | https://github.com/jakartaee/common-annotations-api |
| Jakarta Activation / XML Bind APIs | via springdoc | EDL-1.0 (BSD-3-Clause) | https://github.com/jakartaee |

Compile-only APIs (Jakarta Servlet, Jakarta WS-RS, Jakarta Persistence, the OSGi/bnd
annotations, XStream parser support) are not shipped in any artifact.

## Build-time only

| Component | Version | License | Project |
| --- | --- | --- | --- |
| Gradle | 9.9.3 | Apache-2.0 | https://github.com/gradle/gradle |
| Protobuf Gradle Plugin | 0.10.0 | BSD-3-Clause | https://github.com/google/protobuf-gradle-plugin |
| Lombok | 1.18.48 | MIT | https://github.com/projectlombok/lombok |
| Spotless + palantir-java-format | see `build.gradle.kts` | Apache-2.0 | https://github.com/diffplug/spotless |
| JUnit 5 | via Boot BOM | EPL-2.0 | https://github.com/junit-team/junit5 |
| Mockito | via Boot BOM | MIT | https://github.com/mockito/mockito |
| Datafaker | 3.0.0 | Apache-2.0 | https://github.com/datafaker-net/datafaker |
| JMH | via benchmarks module | GPL-2.0-with-classpath-exception | https://github.com/openjdk/jmh |

JMH is used only by the `shiguchi-benchmarks` module, which is not published and not
part of any distributed artifact.

## Distributed bundles

- `shiguchi-cursus-cli` ships as a fat jar (`cursus-all.jar`, attached to the GitHub Release,
  not published to Maven Central). It embeds picocli, `grpc-netty-shaded` (which contains Netty),
  the gRPC services and protobuf-java, all Apache-2.0 or BSD-3-Clause. Nothing is relocated.
- The `sample-full` OCI image is built on the Eclipse Temurin JRE image
  (GPL-2.0-with-classpath-exception; the operating-system layer carries its own licenses).

## Bundled web console assets (`shiguchi-ui`)

The `shiguchi-ui` module ships pre-built static assets compiled from `shiguchi-ui-frontend`.
Those bundles embed the production dependencies listed in `package.json` and their
transitive packages. By the lock file, 98 of 113 are MIT and 9 Apache-2.0. The named
direct dependencies:

| Component | Version | License | Project |
| --- | --- | --- | --- |
| React / React DOM | 19.3.x | MIT | https://github.com/facebook/react |
| Monaco Editor (`monaco-editor`, `@monaco-editor/react`) | 0.58.x / 4.6.x | MIT | https://github.com/microsoft/monaco-editor |
| GraphiQL (`graphiql`, `@graphiql/react`, `@graphiql/toolkit`) | 6.0.x / 1.0.x | MIT | https://github.com/graphql/graphiql |
| graphql-js / graphql-ws | 17.1.x / 6.4.x | MIT | https://github.com/graphql/graphql-js |
| Zustand | 5.0.x | MIT | https://github.com/pmndrs/zustand |
| react-resizable-panels | 4.27.x | MIT | https://github.com/bvaughn/react-resizable-panels |
| Tailwind CSS (generated styles) | 4.3.x | MIT | https://github.com/tailwindlabs/tailwindcss |
| DOMPurify (via Monaco) | 3.5.x | Apache-2.0 (dual: MPL-2.0 OR Apache-2.0) | https://github.com/cure53/DOMPurify |

Other transitive licenses in the production tree: `argparse` (PSF-2.0), `entities`
(BSD-2-Clause), `tslib` (0BSD) and two BlueOak-1.0.0 packages. The build tools (Vite,
TypeScript, PostCSS, Lightning CSS, caniuse-lite) are not shipped in the bundle.

The licence list for the bundle comes from `package-lock.json`; it was not read from the built
assets.

## Reporting an attribution problem

If a component is missing, misattributed, or its license is stated incorrectly, please open
an issue — attribution fixes are treated as bugs.
