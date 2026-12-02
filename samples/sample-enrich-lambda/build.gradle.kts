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
    implementation("io.github.appiaworks:shiguchi-graphql-spring-boot4-starter:$gatewayVersion")
    implementation("io.github.appiaworks:shiguchi-graphql:$gatewayVersion")
    // GrpcRouteRegistry: the channels the afterRestore hook idles.
    implementation("io.github.appiaworks:shiguchi-core:$gatewayVersion")
    // shiguchi/graphql.proto for protoc, and the GraphQlProto classes the generated code refers to.
    implementation("io.github.appiaworks:shiguchi-proto:$gatewayVersion")

    implementation("com.amazonaws:aws-lambda-java-core:1.4.1")
    implementation("com.amazonaws:aws-lambda-java-events:3.16.1")
    // SnapStart runtime hooks. On a JVM without CRaC the calls are no-ops.
    implementation("io.github.crac:org-crac:0.1.3")
    implementation("tools.jackson.core:jackson-databind")

    // STATIC mode reads the schema from the generated *Grpc classes: nothing is fetched from the
    // backend while the snapshot is taken.
    implementation("com.google.protobuf:protobuf-java:4.36.2")
    implementation("io.grpc:grpc-protobuf:1.85.1")
    implementation("io.grpc:grpc-stub:1.85.1")
    implementation("io.grpc:grpc-netty:1.85.1")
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

// Lambda cannot load a Spring Boot fat jar (nested BOOT-INF/lib jars), so there is no bootJar. The
// deployable is the plain Lambda zip layout: classes and resources at the root, every runtime
// dependency as its own jar under lib/. Separate jars also keep each library's
// META-INF/spring/*.imports intact, which a shaded jar would overwrite.
tasks.bootJar { enabled = false }

val buildZip = tasks.register<Zip>("buildZip") {
    group = "build"
    description = "Packages the function as a Lambda deployment zip."
    archiveFileName.set("sample-enrich-lambda.zip")
    destinationDirectory.set(layout.buildDirectory.dir("distributions"))
    // Classes and resources at the root, every runtime jar under lib/: the Java runtime's zip layout.
    from(sourceSets.main.get().output)
    into("lib") { from(configurations.runtimeClasspath) }
}

tasks.named("assemble") { dependsOn(buildZip) }

tasks.withType<Test> { useJUnitPlatform() }
