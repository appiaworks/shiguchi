import java.time.Duration

plugins {
    id("org.springframework.boot") version "4.1.2"
    id("io.spring.dependency-management") version "1.1.7"
    java
}

group = "dev.appiaworks.shiguchi.sample"

val gatewayVersion = providers.gradleProperty("gatewayVersion").get()

dependencies {
    implementation("io.github.appiaworks:shiguchi-spring-boot4-autoconfigure:$gatewayVersion")
    implementation("io.github.appiaworks:shiguchi-core:$gatewayVersion")
    implementation("io.github.appiaworks:shiguchi-rest:$gatewayVersion")

    // Per-object authorization: the OpenFGA client used by the custom GatewayAuthorizer.
    // The official openfga/spring-boot-starter is deliberately NOT used — it is servlet-only
    // (@PreAuthorize/@fga) and this gateway is reactive WebFlux end to end. The raw SDK
    // returns CompletableFuture, which bridges to Mono without blocking.
    implementation("dev.openfga:openfga-sdk:0.11.2")

    // Decision cache. Caffeine is already on the classpath transitively via the gateway,
    // but declare it explicitly since this sample uses it directly.
    implementation("com.github.ben-manes.caffeine:caffeine:3.3.1")

    // JWT resource server — the caller identity the FGA check is performed for.
    implementation("org.springframework.boot:spring-boot-starter-oauth2-resource-server")

    testImplementation("org.springframework.boot:spring-boot-starter-test")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

tasks.withType<Test> {
    useJUnitPlatform()
}

// The authorizer against a real server in a container (Testcontainers). On demand only: `check` and
// `build` do not run it, so the normal build needs no Docker. Run it with
//   ./gradlew -p samples sample-openfga-authz:integrationTest
// against Docker or Podman (CONTRIBUTING.md, "Integration tests").
testing {
    suites {
        register<JvmTestSuite>("integrationTest") {
            useJUnitJupiter()
            dependencies {
                implementation(project())
                implementation("org.springframework.boot:spring-boot-starter-test")
                implementation("io.projectreactor:reactor-test")
                implementation("org.testcontainers:testcontainers-junit-jupiter")
            }
            targets.all {
                testTask.configure {
                    description = "Runs the authorizer against a real OpenFGA in a container (needs Docker or Podman)."
                    // The container starts on first use; this keeps a stuck pull from hanging the build.
                    timeout = Duration.ofMinutes(10)
                    testLogging { events("passed", "skipped", "failed") }
                }
            }
        }
    }
}

// The tests build the authorizer and its client themselves, so they see what the application compiles against.
configurations["integrationTestImplementation"].extendsFrom(configurations.implementation.get())

tasks.bootBuildImage {
    val registry = project.findProperty("imageRegistry")?.toString() ?: ""
    val tag = if (registry.isNotEmpty()) "$registry/shiguchi/sample-openfga-authz:${project.version}"
              else "shiguchi/sample-openfga-authz:${project.version}"
    imageName.set(tag)
    builder.set("paketobuildpacks/builder-jammy-tiny")
    environment.set(mapOf("BP_JVM_VERSION" to "25"))
    publish.set(project.hasProperty("imageRegistry"))
}
