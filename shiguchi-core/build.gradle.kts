dependencies {
    implementation(platform(libs.spring.boot4.bom))
    api(project(":shiguchi-proto"))
    // The JSON serde and type converters, usable without the gateway.
    api(project(":protobuf-java-extras"))
    api(libs.protobuf.java)
    api(libs.protobuf.java.util)
    api(libs.proto.common.protos)
    api(libs.grpc.services)
    api(libs.grpc.stub)
    api(libs.grpc.protobuf)
    // SCG GrpcSslConfigurer needs unshaded grpc-netty at runtime — expose to consumers.
    runtimeOnly(libs.grpc.netty)
    api(libs.caffeine)

    implementation(libs.spring.boot.autoconfigure)
    // Core is not a web module: it needs PathPattern (spring-web) to match route templates and
    // Flux (reactor-core) to merge ordered streams, not a server, a codec stack or WebFlux. The
    // starter pulled all of that in, so anything depending on core inherited an embedded Netty
    // server it may not want. The WebFlux modules declare the starter themselves.
    implementation(libs.spring.web)
    implementation(libs.reactor.core)
    // Was arriving transitively through the starter, which is why it was never declared.
    implementation(libs.slf4j.api)
    implementation("tools.jackson.core:jackson-databind")
    // The compiled serde tiers (Tier 1 typed writers, Tier 2 serializers): generated with the
    // ClassFile API, so only on Java 25+. On an older JVM the jar is never loaded; REST responses
    // take Tier 0 and the GraphQL and request paths the reflective converter, same output.
    runtimeOnly(project(":protobuf-java-extras-classfile"))

    compileOnly(libs.lombok)
    annotationProcessor(libs.lombok)

    testImplementation(libs.spring.boot.starter.test)
    testImplementation(libs.reactor.test)
    testImplementation(libs.datafaker)
    testImplementation(libs.grpc.inprocess)
    // A real Redis behind RedisCacheManager for the SPRING cache store: its codecs must survive
    // every value serializer a RedisCache can be configured with.
    testImplementation("org.springframework.boot:spring-boot-starter-data-redis-reactive")
    testImplementation("com.github.codemonstur:embedded-redis:1.4.4")
    testImplementation("io.lettuce:lettuce-core:7.9.0.RELEASE")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}
// ConfigurationReferenceDriftTest reads the hand-written reference; without declaring it, a docs-only
// change would leave the test up to date and the drift unnoticed.
tasks.test {
    inputs.dir(rootProject.layout.projectDirectory.dir("docs/reference")).withPropertyName("configurationReference")
    inputs.dir(rootProject.layout.projectDirectory.dir("docs/guides")).withPropertyName("guides")
}
