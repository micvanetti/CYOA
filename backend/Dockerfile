# Build:  docker build -t adventure-backend backend
# Run:    docker run -p 8081:8081 -e OPENAI_API_KEY=... -e DB_URL=jdbc:postgresql://host:5432/adventure \
#                    -e DB_USER=... -e DB_PASSWORD=... adventure-backend

# ---- build stage: Maven and a full JDK, thrown away afterwards
FROM maven:3.9-eclipse-temurin-25 AS build
WORKDIR /build
COPY pom.xml .
RUN mvn -B -q dependency:go-offline            # cached until pom.xml changes
COPY src src
RUN mvn -B -q -DskipTests package              # the tests need Docker themselves, so they run in CI, not here

# ---- runtime stage: only a JRE, running as a normal user
FROM eclipse-temurin:25-jre
RUN useradd --system --uid 10001 --home-dir /app app
WORKDIR /app
COPY --from=build /build/target/*.jar app.jar
COPY --chown=app:app library library           # the ready-made books; the app also writes descriptions back into these files
USER app
EXPOSE 8081
# Container health checks should call GET /actuator/health (UP only while the database answers).
ENTRYPOINT ["java", "-XX:MaxRAMPercentage=75", "-jar", "app.jar"]
