import org.gradle.api.tasks.SourceSetContainer

// A Jackson 3 module that reads and writes proto messages through protobuf-java-extras' ProtoJson,
// so an ObjectMapper produces what the gateway emits and accepts what it accepts. Databind lives
// here, never in protobuf-java-extras (which keeps to Jackson's streaming API): this module is the
// opt-in for a client that wants Jackson.
//
// The kitchen-sink messages of protobuf-java-extras' own tests drive the parity tests.
evaluationDependsOn(":protobuf-java-extras")
val extrasTestOutput = project(":protobuf-java-extras").extensions.getByType<SourceSetContainer>()["test"].output

dependencies {
    api(project(":protobuf-java-extras"))
    api("tools.jackson.core:jackson-databind:3.1.8")

    testImplementation(platform(libs.spring.boot4.bom))
    testImplementation("org.junit.jupiter:junit-jupiter")
    testImplementation("org.assertj:assertj-core")
    testImplementation(extrasTestOutput)
    // The compiled tiers, so the parity tests cover them on Java 25+.
    testRuntimeOnly(project(":protobuf-java-extras-classfile"))
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}
