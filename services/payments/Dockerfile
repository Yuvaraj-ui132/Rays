# syntax=docker/dockerfile:1

# Stage 1: Dependency cache + Maven fat JAR build
FROM maven:3.9.9-eclipse-temurin-21 AS builder
WORKDIR /workspace

COPY pom.xml ./
RUN mkdir -p /root/.m2 \
    && printf '<settings><mirrors><mirror><id>google-maven-central</id><mirrorOf>central</mirrorOf><url>https://maven-central.storage-download.googleapis.com/maven2</url></mirror></mirrors></settings>\n' > /root/.m2/settings.xml

COPY src ./src
RUN mvn clean package -DskipTests -B \
    && printf 'import java.net.URI;\nimport java.net.http.HttpClient;\nimport java.net.http.HttpRequest;\nimport java.net.http.HttpResponse;\nimport java.time.Duration;\npublic class HealthCheck {\n  public static void main(String[] args) throws Exception {\n    String port = System.getenv("PORT");\n    if (port == null || port.isBlank()) port = "8080";\n    var client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();\n    var req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/actuator/health")).timeout(Duration.ofSeconds(3)).GET().build();\n    int code = client.send(req, HttpResponse.BodyHandlers.discarding()).statusCode();\n    System.exit(code == 200 ? 0 : 1);\n  }\n}\n' > /tmp/HealthCheck.java \
    && javac -d /tmp /tmp/HealthCheck.java

# Stage 2: Minimal non-root JRE runtime
FROM eclipse-temurin:21.0.13.1_2-jre-jammy AS runtime
WORKDIR /app

RUN groupadd --system rayspay \
    && useradd --system --gid rayspay --home-dir /app --shell /usr/sbin/nologin rayspay

COPY --from=builder --chown=rayspay:rayspay /workspace/target/*.jar /app/app.jar
COPY --from=builder --chown=rayspay:rayspay /tmp/HealthCheck.class /app/HealthCheck.class

USER rayspay

ENV JAVA_OPTS="-XX:+UseContainerSupport -Xmx256m -Xms64m -XX:+UseSerialGC -XX:MaxMetaspaceSize=160m -Djava.security.egd=file:/dev/./urandom"
EXPOSE 8080

HEALTHCHECK --interval=30s --timeout=5s --start-period=45s --retries=3 \
    CMD ["java", "-cp", "/app", "HealthCheck"]

ENTRYPOINT ["sh", "-c", "exec java $JAVA_OPTS -Dserver.port=${PORT:-8080} -jar /app/app.jar"]
