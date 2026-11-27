# The backend for the public demo. Built from the repository root: docker compose does this (deploy/docker-compose.yml).
FROM eclipse-temurin:21-jdk AS build
WORKDIR /src
COPY .mvn .mvn
COPY mvnw pom.xml ./
COPY asp-simulator asp-simulator
COPY rulepacks rulepacks
COPY backend backend
RUN --mount=type=cache,target=/root/.m2 ./mvnw -B -q -DskipTests -pl backend -am package

FROM eclipse-temurin:21-jre
RUN useradd --system --uid 10001 vat && mkdir -p /data && chown vat /data
COPY --from=build /src/backend/target/backend-0.1.0-SNAPSHOT.jar /app/app.jar
USER vat
WORKDIR /app
ENV JAVA_OPTS="-XX:MaxRAMPercentage=40"
ENTRYPOINT ["sh", "-c", "exec java $JAVA_OPTS -jar /app/app.jar"]
