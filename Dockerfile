# ============================================================================
# Stage 1: Build Stage (Java 25 LTS + Maven 3.9 on Native Host Architecture)
# ============================================================================
FROM --platform=$BUILDPLATFORM maven:3.9-eclipse-temurin-25 AS builder
WORKDIR /workspace

COPY pom.xml ./
COPY src/ src/
RUN mvn clean package -DskipTests -B && \
    java -Djarmode=tools -jar target/pfm-core-ledger-java-*.jar extract --layers --destination extracted

# ============================================================================
# Stage 2: Target Architecture JRE Stage (Arm64 Java 25 LTS Minimal JRE)
# ============================================================================
FROM --platform=$TARGETPLATFORM eclipse-temurin:25-jre AS jre

# ============================================================================
# Stage 3: Runtime Stage (Google Distroless Base + Java 25 LTS Minimal JRE)
# Zero shell, non-root user (UID 65532), Virtual Threads & ZGC Generational
# ============================================================================
FROM --platform=$TARGETPLATFORM gcr.io/distroless/base-debian12:nonroot
WORKDIR /application

COPY --from=jre /opt/java/openjdk /opt/java/openjdk
COPY --from=builder /workspace/extracted/dependencies/ ./
COPY --from=builder /workspace/extracted/spring-boot-loader/ ./
COPY --from=builder /workspace/extracted/snapshot-dependencies/ ./
COPY --from=builder /workspace/extracted/application/ ./

ENV PATH="/opt/java/openjdk/bin:${PATH}" \
    OTEL_SERVICE_NAME="pfm-core-ledger-java" \
    OTEL_EXPORTER_OTLP_ENDPOINT="http://127.0.0.1:4318" \
    OTEL_TRACES_SAMPLER="parentbased_traceidratio" \
    JAVA_TOOL_OPTIONS="-XX:+UseSerialGC -Xmx240m -Xms128m -XX:MaxMetaspaceSize=110m -Xss256k -Dspring.threads.virtual.enabled=true"

EXPOSE 18200 18210
USER nonroot:nonroot

ENTRYPOINT ["/opt/java/openjdk/bin/java", "-jar", "/application/pfm-core-ledger-java-1.0.0-SNAPSHOT.jar"]
