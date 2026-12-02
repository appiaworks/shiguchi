import java.time.Duration

plugins {
    id("org.springframework.boot") version "4.1.2"
    id("io.spring.dependency-management") version "1.1.7"
    id("com.google.protobuf") version "0.10.1"
    java
}

group = "dev.appiaworks.shiguchi.sample"

// DGS 12.1 needs json-path 3; the Boot 4.1 BOM holds it at 2.10 (docs/operations/troubleshooting.md).
extra["json-path.version"] = "3.0.0"

val gatewayVersion = providers.gradleProperty("gatewayVersion").get()

dependencies {
    // The GraphQL loaders, caches and the Enricher. No web server is started (application.yml).
    implementation("io.github.appiaworks:shiguchi-graphql-spring-boot4-starter:$gatewayVersion")
    // The starter exposes the library at runtime only; Enricher, EnrichmentPlan and
    // DataLoaderCaches are compiled against, so it is declared here.
    implementation("io.github.appiaworks:shiguchi-graphql:$gatewayVersion")
    // ProtoJson: SampleProducer turns JSON lines into Book and Author messages with it.
    implementation("io.github.appiaworks:protobuf-java-extras:$gatewayVersion")

    // Kafka: the plain client, no Spring Kafka, so the poll / enrich / bulk / commit loop is in view.
    implementation("org.apache.kafka:kafka-clients")
    // JSON for record values and OpenSearch bodies. OpenSearch is called over java.net.http.
    implementation("tools.jackson.core:jackson-databind")

    // The in-process gRPC backend (the Author service), compiled from src/main/proto.
    implementation("com.google.protobuf:protobuf-java:4.36.2")
    implementation("io.grpc:grpc-protobuf:1.85.1")
    implementation("io.grpc:grpc-stub:1.85.1")
    implementation("io.grpc:grpc-netty:1.85.1")
    // A BindableService bean is served on spring.grpc.server.port.
    implementation("org.springframework.boot:spring-boot-starter-grpc-server")
    compileOnly("org.apache.tomcat:annotations-api:6.0.53") // javax.annotation.Generated on JDK 9+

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

tasks.withType<Test> { useJUnitPlatform() }

// Real Kafka and OpenSearch in containers (Testcontainers), driven through the running application.
// On demand only: `check` and `build` do not run it, so the normal build needs no Docker. Run it with
//   ./gradlew -p samples sample-enrich-kafka-opensearch:integrationTest
// against Docker or Podman (CONTRIBUTING.md, "Integration tests").
testing {
    suites {
        register<JvmTestSuite>("integrationTest") {
            useJUnitJupiter()
            dependencies {
                implementation(project())
                implementation("org.springframework.boot:spring-boot-starter-test")
                implementation("org.testcontainers:testcontainers-junit-jupiter")
                implementation("org.testcontainers:testcontainers-kafka")
            }
            targets.all {
                testTask.configure {
                    description = "Runs the pipeline against Kafka and OpenSearch in containers (needs Docker or Podman)."
                    // Containers start on first use; this keeps a stuck pull or broker from hanging the build.
                    timeout = Duration.ofMinutes(15)
                    testLogging { events("passed", "skipped", "failed") }
                }
            }
        }
    }
}

// The tests use the generated messages, the Kafka client and the gRPC backend directly, so they see
// everything the application compiles against.
configurations["integrationTestImplementation"].extendsFrom(configurations.implementation.get())

// Two classes have a main method; the application is this one.
springBoot { mainClass = "dev.appiaworks.shiguchi.sample.enrich.kafka.SampleEnrichKafkaApplication" }

// Sends JSON lines from stdin as protobuf Book or Author records:
//   ./gradlew produce --args="--topic books --header tenant=acme" < books.jsonl
tasks.register<JavaExec>("produce") {
    group = "application"
    description = "Reads JSON lines from stdin and sends them to Kafka as protobuf Book or Author messages."
    classpath = sourceSets.main.get().runtimeClasspath
    mainClass = "dev.appiaworks.shiguchi.sample.enrich.kafka.SampleProducer"
    standardInput = System.`in`
}
