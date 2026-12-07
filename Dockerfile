# ============================================================================
# Stage 1: Build Stage (Java 25 LTS + Maven 3.9 + Spring AOT)
# ============================================================================
FROM --platform=$BUILDPLATFORM maven:3.9-eclipse-temurin-25 AS builder
WORKDIR /workspace

COPY pom.xml ./
COPY src/ src/
RUN mvn clean package -Pnative-aot -DskipTests -B && \
    java -Djarmode=tools -jar target/pfm-core-ledger-java-*.jar extract --destination /app

# ============================================================================
# Stage 2: Target Architecture JRE + AppCDS Training (Arm64 Java 25 LTS)
# Generates /app/app.jsa on the target architecture matching CompactObjectHeaders
# ============================================================================
FROM eclipse-temurin:25-jre AS cds-builder
WORKDIR /app

COPY --from=builder /app ./
RUN java \
    -XX:+UnlockExperimentalVMOptions \
    -XX:+UseCompactObjectHeaders \
    -XX:ArchiveClassesAtExit=/app/app.jsa \
    -Dspring.context.exit=onRefresh \
    -Dspring.aot.enabled=false \
    -Dspring.flyway.enabled=false \
    -Dspring.autoconfigure.exclude=org.springframework.boot.data.jdbc.autoconfigure.DataJdbcRepositoriesAutoConfiguration \
    -Dspring.jpa.hibernate.ddl-auto=none \
    -Dspring.jpa.properties.hibernate.boot.allow_jdbc_metadata_access=false \
    -Dspring.jpa.database-platform=org.hibernate.dialect.PostgreSQLDialect \
    -Dspring.datasource.hikari.initialization-fail-timeout=-1 \
    -Dspring.datasource.url=jdbc:postgresql://127.0.0.1:1/pfm_core_ledger \
    -Dkafka.consumer-enabled=false \
    -Dgrpc.server.port=0 \
    -Dserver.port=0 \
    -Dmanagement.otlp.tracing.export.enabled=false \
    -jar /app/pfm-core-ledger-java-1.0.0-SNAPSHOT.jar && \
    ls -lh /app/app.jsa

# ============================================================================
# Stage 3: Runtime Stage (Google Distroless Base + Java 25 LTS Minimal JRE)
# Zero shell, non-root user (UID 65532), Spring AOT + AppCDS (/app/app.jsa)
# Tuned for AWS ECS Fargate linux/arm64 (0.5 vCPU / 1 GB RAM)
# ============================================================================
FROM gcr.io/distroless/base-debian12:nonroot
WORKDIR /app

COPY --from=cds-builder /opt/java/openjdk /opt/java/openjdk
COPY --from=cds-builder /app /app

ENV PATH="/opt/java/openjdk/bin:${PATH}" \
    OTEL_SERVICE_NAME="pfm-core-ledger-java" \
    OTEL_TRACES_SAMPLER="parentbased_traceidratio" \
    JAVA_TOOL_OPTIONS="-XX:+UnlockExperimentalVMOptions -XX:+UseCompactObjectHeaders -XX:MaxRAMPercentage=72.0 -XX:InitialRAMPercentage=35.0 -XX:MaxMetaspaceSize=96m -XX:ReservedCodeCacheSize=48m -XX:+UseG1GC -XX:-ShrinkHeapInSteps -XX:G1PeriodicGCInterval=15000 -XX:+G1PeriodicGCInvokesConcurrent -XX:+ExitOnOutOfMemoryError -Djava.security.egd=file:/dev/./urandom"

EXPOSE 18200 18210
STOPSIGNAL SIGTERM
USER 65532:65532

ENTRYPOINT ["/opt/java/openjdk/bin/java", "-XX:SharedArchiveFile=/app/app.jsa", "-Dspring.aot.enabled=true", "-jar", "/app/pfm-core-ledger-java-1.0.0-SNAPSHOT.jar"]
