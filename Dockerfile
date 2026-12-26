# syntax=docker/dockerfile:1

# ---------- Build stage ----------
FROM maven:3.9-eclipse-temurin-21 AS build
WORKDIR /workspace

# Resolve dependencies through Google's Maven Central mirror instead of repo.maven.apache.org:
# Maven Central throttles shared cloud build IPs with HTTP 429 "Too Many Requests", which is
# what broke the first Render Docker build. Retries cover transient mirror/network errors too.
COPY docker/maven-settings.xml /root/.m2/settings.xml

# One build step resolves dependencies and packages the jar. The previous separate
# `dependency:go-offline` layer duplicated many repository requests and doubled the chance of
# hitting a rate limit without making the build meaningfully faster.
COPY pom.xml .
COPY src ./src
RUN mvn -B -q -DskipTests \
      -Daether.connector.http.retryHandler.count=5 \
      -Daether.connector.http.retryHandler.interval=2000 \
      package

# ---------- Runtime stage ----------
FROM eclipse-temurin:21-jre
WORKDIR /app

RUN useradd --system --uid 10001 --create-home tomato
USER tomato

COPY --from=build /workspace/target/tomato-live.jar /app/tomato-live.jar

EXPOSE 8080
# Tuned for small containers (e.g. Render free 512 MB): modest heap, low-overhead GC, small stacks.
ENV JAVA_OPTS="-XX:MaxRAMPercentage=60 -XX:+UseSerialGC -Xss512k -Djava.awt.headless=true"

ENTRYPOINT ["sh", "-c", "exec java $JAVA_OPTS -jar /app/tomato-live.jar"]
