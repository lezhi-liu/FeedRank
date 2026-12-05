# syntax=docker/dockerfile:1
# feed-api image. Build context: feed-api/ (docker compose builds it as service `feed-api`).
# Tests are not run here: they need Docker (Testcontainers) and run in CI / `./mvnw test` instead.

FROM eclipse-temurin:21.0.13.1_2-jdk-noble AS build
WORKDIR /src
COPY mvnw pom.xml ./
COPY .mvn .mvn
# Resolve dependencies before copying sources; the BuildKit cache mount keeps ~/.m2 between builds.
RUN --mount=type=cache,target=/root/.m2 ./mvnw -B -q dependency:go-offline
COPY src src
RUN --mount=type=cache,target=/root/.m2 ./mvnw -B -q -DskipTests package \
 && java -Djarmode=tools -jar target/feed-api-*.jar extract --layers --launcher --destination /app

FROM eclipse-temurin:21.0.13.1_2-jre-noble
RUN groupadd --system feedrank && useradd --system --gid feedrank --no-create-home feedrank
WORKDIR /app
# Spring Boot layers, least to most frequently changed, so rebuilds reuse the dependency layers.
COPY --from=build /app/dependencies/ ./
COPY --from=build /app/spring-boot-loader/ ./
COPY --from=build /app/snapshot-dependencies/ ./
COPY --from=build /app/application/ ./
USER feedrank
EXPOSE 8080
ENTRYPOINT ["java", "org.springframework.boot.loader.launch.JarLauncher"]
