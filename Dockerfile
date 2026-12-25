# syntax=docker/dockerfile:1

# ---------- Build stage ----------
FROM maven:3.9-eclipse-temurin-21 AS build
WORKDIR /workspace

# Cache dependencies separately from source changes.
COPY pom.xml .
RUN mvn -B -q dependency:go-offline

COPY src ./src
RUN mvn -B -q -DskipTests package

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
