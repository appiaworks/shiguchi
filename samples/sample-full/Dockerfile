# Deterministic image for the sample-full gateway.
# Built in CI from the bootJar produced by `gradlew -p samples sample-full:bootJar`.
# (Buildpacks/bootBuildImage are avoided here — the rolling Paketo builders have no
# stable JVM buildpack group; a sample app does not need them.)

# Unpack the boot jar into Spring Boot's layers: dependencies change far less often than the
# application, so a new release only ships the small top layers. Running unpacked also skips the
# nested-jar loader.
# The base is pinned by digest (the multi-arch index of 25-jre) so builds are reproducible and a
# retagged upstream image cannot change what ships; Renovate bumps tag and digest together.
FROM eclipse-temurin:25-jre@sha256:daac5882d913911e9e6a8636545b89fa774963a97a2f18f57825d288246ff15a AS extract
WORKDIR /build
# The CI build copies the single boot jar into the build context as app.jar.
COPY app.jar app.jar
RUN java -Djarmode=tools -jar app.jar extract --layers --destination extracted

FROM eclipse-temurin:25-jre@sha256:daac5882d913911e9e6a8636545b89fa774963a97a2f18f57825d288246ff15a
WORKDIR /app
COPY --from=extract /build/extracted/dependencies/ ./
COPY --from=extract /build/extracted/spring-boot-loader/ ./
COPY --from=extract /build/extracted/snapshot-dependencies/ ./
COPY --from=extract /build/extracted/application/ ./

# AOT cache (JDK 25, JEP 483/514/515): a training run records the loaded and linked classes and
# method profiles, and startup then maps them in instead of redoing that work. Measured on this
# app, startup to a refreshed context drops from ~3.3 s to ~1.75 s. spring.context.exit=onRefresh
# stops the training run once the context is up, before the servers bind.
#
# The JVM only uses the cache when a few settings match the training run; otherwise it logs
# "Unable to use AOT cache" and starts normally. They are: compact object headers (on in both),
# compressed oops (on for heaps under 32 GB, so the training heap is pinned small and the build
# host's RAM cannot turn them off), and a collector that supports them, so G1, Parallel or
# Serial. ZGC does not use compressed oops and runs without the cache.
RUN java -XX:+UseCompactObjectHeaders -XX:+UseG1GC -Xmx512m \
        -XX:AOTCacheOutput=app.aot -Dspring.context.exit=onRefresh -jar app.jar

# Compact headers go in JAVA_TOOL_OPTIONS rather than the entrypoint so they stay overridable:
# the Helm chart replaces this variable with its jvm.* values, which keep the flags by default.
# MaxRAMPercentage sizes the heap from the container limit (the JVM default is 25%), leaving the
# rest for Netty's direct buffers and metaspace; ExitOnOutOfMemoryError lets the orchestrator
# restart a JVM that hit an OutOfMemoryError instead of leaving it half-working. Keep the heap
# under 32 GB, or the AOT cache is skipped (see above): 65% of a host over ~49 GB with no memory
# limit does that, so set a limit or lower the percentage there.
ENV JAVA_TOOL_OPTIONS="-XX:+UseCompactObjectHeaders -XX:MaxRAMPercentage=65 -XX:+ExitOnOutOfMemoryError"

# Run as an unprivileged user. 1000 matches the chart's runAsUser/fsGroup. The layers and the AOT
# cache are world-readable and written once at build time, so the process needs no write access
# to /app (it can run with a read-only root filesystem).
USER 1000:1000
EXPOSE 8080
ENTRYPOINT ["java", "-XX:AOTCache=app.aot", "-jar", "app.jar"]
