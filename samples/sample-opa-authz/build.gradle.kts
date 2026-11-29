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

    // OPA has no Java client SDK worth depending on — its data API is a plain HTTP POST of a
    // JSON document. WebClient is already on the classpath via the gateway, so the whole
    // integration is one bean and no new dependency.
    implementation("org.springframework.boot:spring-boot-starter-webflux")

    // JWT resource server — the caller identity that goes into the OPA input document.
    implementation("org.springframework.boot:spring-boot-starter-oauth2-resource-server")

    testImplementation("org.springframework.boot:spring-boot-starter-test")
    testImplementation("io.projectreactor:reactor-test")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

tasks.withType<Test> {
    useJUnitPlatform()
}

// The authorizer against a real server in a container (Testcontainers). On demand only: `check` and
// `build` do not run it, so the normal build needs no Docker. Run it with
//   ./gradlew -p samples sample-opa-authz:integrationTest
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
                    description = "Runs the authorizer against the sample's policy on a real OPA in a container (needs Docker or Podman)."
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
    val tag = if (registry.isNotEmpty()) "$registry/shiguchi/sample-opa-authz:${project.version}"
              else "shiguchi/sample-opa-authz:${project.version}"
    imageName.set(tag)
    builder.set("paketobuildpacks/builder-jammy-tiny")
    environment.set(mapOf("BP_JVM_VERSION" to "25"))
    publish.set(project.hasProperty("imageRegistry"))
}
