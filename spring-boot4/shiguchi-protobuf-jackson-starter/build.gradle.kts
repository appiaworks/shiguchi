// Spring Boot 4 wiring for protobuf-java-extras-jackson: a ProtobufModule bean, which Boot's
// JsonMapper picks up. Inside a gateway it speaks the gateway's dialect (the ProtoJson bean);
// without one it uses ProtoJson.defaults(). The gateway is optional: this starter does not pull it.
dependencies {
    api(project(":protobuf-java-extras-jackson"))
    api(platform(libs.spring.boot4.bom))
    api("org.springframework.boot:spring-boot-starter-jackson")
    compileOnly(libs.spring.boot.autoconfigure)

    testImplementation(project(":shiguchi-spring-boot4-autoconfigure"))
    testImplementation(libs.spring.boot.starter.test)
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}
