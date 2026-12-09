# Jackson 3 module for protobuf messages

`protobuf-java-extras-jackson` teaches a Jackson 3 (`tools.jackson`) `ObjectMapper` to read and
write protobuf messages through [`ProtoJson`](proto-serde-standalone.md#json). Use it when a client
or a service wants Jackson but must agree with the gateway on every byte: a message written by the
mapper is what the gateway's REST surface writes, `google.type` messages as ISO text and 64-bit
integers as strings included, and what the gateway accepts the mapper reads.

The module adds no serde of its own. It hands each message to `ProtoJson`, so the compiled tiers
(Java 25+, `protobuf-java-extras-classfile`) speed Jackson up too, and the
[parity tests](#parity) hold the two to the same output.

## Dependency

```kotlin
dependencies {
    implementation("io.github.appiaworks:protobuf-java-extras-jackson:<version>")
}
```

It brings `protobuf-java-extras` and `jackson-databind` 3. `protobuf-java-extras` itself stays on
`jackson-core`: databind lives only here. The module is found through `ServiceLoader`, so
`JsonMapper.builder().findAndAddModules()` registers it with the default dialect.

## Use

```java
JsonMapper mapper = JsonMapper.builder()
        .addModule(new ProtobufModule())
        .build();

String json = mapper.writeValueAsString(order);          // also as a field of a POJO or record
Order back  = mapper.readValue(json, Order.class);
```

Any message class, or builder, serialises. A generated class deserialises, and so does `Message` or
`DynamicMessage` when the property's declared type is the generated class (Jackson needs a concrete
type to build). A value that does not fit the message surfaces as a `DatabindException` carrying the
reason `ProtoJson` gives, with the JSON location.

## Dialect and options

`new ProtobufModule()` speaks `ProtoJson.defaults()`: the gateway's dialect. To change it, build a
`ProtoJson` and pass it in; every option and your own `ProtoScalarCodec`s apply:

```java
ProtoJson json = ProtoJson.builder()
        .preserveProtoFieldNames(true)
        .enumsAsInts(true)
        .durationFormat(ProtoJson.DurationFormat.ISO_8601)
        .scalar(new MoneyCodec())
        .build();

JsonMapper mapper = JsonMapper.builder().addModule(new ProtobufModule(json)).build();
```

To match a running gateway exactly, build the `ProtoJson` from the same `shiguchi.json.*`
configuration (`GatewayJsonSettings.protoJson`), or take the gateway's `ProtoJson` bean, see below.

## Spring Boot 4

```kotlin
dependencies {
    implementation("io.github.appiaworks:shiguchi-protobuf-jackson-spring-boot4-starter:<version>")
}
```

The starter registers a `ProtobufModule` bean, which Boot's `JsonMapper` picks up, so a controller,
a `RestClient` or a message converter reads and writes protos with no further setup. The module uses
the application's `ProtoJson` bean:

- inside a gateway that is the gateway's own bean, built from `shiguchi.json.*`, the global print
  options and every `ProtoScalarCodec` bean, so a controller returning a message writes what the
  REST surface writes;
- without one, `ProtoJson.defaults()`.

Define your own `ProtoJson` bean to change the dialect for both, or your own `ProtobufModule` bean to
replace the module. The starter has no properties of its own, and it does not require the gateway.

## Cost

The module delegates to `ProtoJson`, so what it adds is the adapter. `JacksonProtoBenchmark`
measures an 8-item order (6 scalars, 8 nested messages, a map and a Timestamp) on JDK 25:

| Leg | `ProtoJson` direct | Through the Jackson mapper |
|---|---|---|
| write to `String` | 1.70 µs | 1.82 µs |
| read from `String` | 3.93 µs | 4.03 µs |

That is about 3 to 7 % over calling `ProtoJson`, so use the mapper when you need Jackson for the rest
of the object graph. Run it with `./gradlew :shiguchi-benchmarks:jmh -Pjmh.includes=JacksonProto`.

## Parity

The module's tests run randomly generated kitchen-sink messages (the `protobuf-java-extras` test
fixtures: every scalar, 64-bit integers, enums, maps, repeated and oneof fields, wrappers, `Struct`
and `Any`, `google.type`) through a mapper and through `ProtoJson` directly, in both directions, and
compare the result. They also cover a custom dialect, messages as record components, list items and
map values, builders, `DynamicMessage`, single-value messages and the error cases. Any difference is
a bug in the module.
