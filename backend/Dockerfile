# Build:  docker build -t adventure-backend backend
# Run:    docker run -p 8081:8081 -e OPENAI_API_KEY=... -e DB_URL=jdbc:postgresql://host:5432/adventure \
#                    -e DB_USER=... -e DB_PASSWORD=... adventure-backend

# Base images are pinned by digest, so a build always uses exactly these bytes. Dependabot proposes newer digests.
# ---- build stage: Maven and a full JDK, thrown away afterwards
FROM maven:3.10.0-eclipse-temurin-27@sha256:a83dca2f65c72ace081f55a63231adbd6d88741caa4fdc68f7d5c9e450d1070c AS build
WORKDIR /build
COPY pom.xml .
RUN mvn -B -q dependency:go-offline            # cached until pom.xml changes
COPY src src
RUN mvn -B -q -DskipTests package              # the tests need Docker themselves, so they run in CI, not here

# ---- runtime stage: only a JRE, running as a normal user
FROM eclipse-temurin:25-jre@sha256:9d77fb5aea608a432ba5d27f56955e785b8f7f2f646672f702d1c662d4de556c
RUN useradd --system --uid 10001 --home-dir /app app
WORKDIR /app
COPY --from=build /build/target/*.jar app.jar
COPY --chown=app:app library library           # the ready-made books
USER app
EXPOSE 8081
# Container health checks should call GET /actuator/health (UP only while the database answers).
ENTRYPOINT ["java", "-XX:MaxRAMPercentage=75", "-jar", "app.jar"]
