// A Flink job, not a Spring Boot app: there is no Boot plugin and no boot jar. The Boot BOM is
// imported only to keep the gateway's Spring, gRPC and Jackson versions aligned.
plugins {
    id("io.spring.dependency-management") version "1.1.7"
    id("com.google.protobuf") version "0.10.1"
    java
    application
}

group = "dev.appiaworks.shiguchi.sample"

// DGS 12.1 needs json-path 3; the Boot 4.1 BOM holds it at 2.10 (docs/operations/troubleshooting.md).
extra["json-path.version"] = "3.0.0"

val gatewayVersion = providers.gradleProperty("gatewayVersion").get()
val flinkVersion = "2.3.0"

dependencyManagement {
    imports { mavenBom("org.springframework.boot:spring-boot-dependencies:4.1.2") }
}

// Flink and Spring Boot both bring a logging backend. Spring Boot's (Logback, with log4j-to-slf4j
// for log4j-api callers) is kept; Flink's log4j binding would give SLF4J two providers.
configurations.all {
    exclude(group = "org.apache.logging.log4j", module = "log4j-slf4j-impl")
    exclude(group = "org.apache.logging.log4j", module = "log4j-slf4j2-impl")
    exclude(group = "org.apache.logging.log4j", module = "log4j-core")
    exclude(group = "org.apache.logging.log4j", module = "log4j-1.2-api")
}

// Kryo and Flink's serializers reflect into JDK internals on Java 17+.
val flinkJvmArgs = listOf(
    "java.lang", "java.lang.reflect", "java.lang.invoke", "java.io", "java.math", "java.net",
    "java.nio", "java.text", "java.time", "java.util", "java.util.concurrent",
    "java.util.concurrent.atomic", "java.util.concurrent.locks", "sun.nio.ch",
).map { "--add-opens=java.base/$it=ALL-UNNAMED" }

dependencies {
    // The Enricher: the GraphQL surface's batch loaders and per-type cache, here without a web server.
    implementation("io.github.appiaworks:shiguchi-graphql-spring-boot4-starter:$gatewayVersion")
    implementation("io.github.appiaworks:shiguchi-graphql:$gatewayVersion")
    // shiguchi/graphql.proto, which shop.proto imports for its relationship annotations.
    implementation("io.github.appiaworks:shiguchi-proto:$gatewayVersion")

    // Flink is on the implementation classpath so `./gradlew run` starts a local MiniCluster. In a
    // job jar submitted to a cluster these two are compileOnly: the cluster provides them.
    implementation("org.apache.flink:flink-streaming-java:$flinkVersion")
    implementation("org.apache.flink:flink-clients:$flinkVersion")

    // The demo customer backend (generated stubs, server reflection for DYNAMIC mode).
    implementation("com.google.protobuf:protobuf-java:4.36.2")
    implementation("io.grpc:grpc-protobuf:1.85.1")
    implementation("io.grpc:grpc-stub:1.85.1")
    implementation("io.grpc:grpc-services:1.85.1")
    implementation("io.grpc:grpc-netty:1.85.1")
    compileOnly("org.apache.tomcat:annotations-api:6.0.53")

    testImplementation("org.apache.flink:flink-test-utils:$flinkVersion")
    testImplementation("org.springframework.boot:spring-boot-starter-test")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

protobuf {
    protoc { artifact = "com.google.protobuf:protoc:4.36.2" }
    plugins {
        create("grpc") { artifact = "io.grpc:protoc-gen-grpc-java:1.85.1" }
    }
    generateProtoTasks {
        all().forEach { task -> task.plugins { maybeCreate("grpc") } }
    }
}

application {
    mainClass = "dev.appiaworks.shiguchi.sample.enrich.flink.EnrichFlinkJob"
    applicationDefaultJvmArgs = flinkJvmArgs
}

tasks.withType<Test> {
    useJUnitPlatform()
    jvmArgs(flinkJvmArgs)
    // Logging belongs to the TaskManager: Spring Boot does not reconfigure it (SharedSpringContext sets
    // the same default when nothing else has).
    systemProperty("org.springframework.boot.logging.LoggingSystem", "none")
}
