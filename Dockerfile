FROM maven:3.9.11-eclipse-temurin-21 AS build
WORKDIR /build
COPY pom.xml maven-settings.xml ./
COPY src ./src
RUN mvn -B -ntp -s /build/maven-settings.xml -DskipTests package
FROM eclipse-temurin:21-jre
WORKDIR /app
COPY --from=build /build/target/tomato-live-0.1.0.jar /app/app.jar
RUN apt-get update && apt-get install -y --no-install-recommends redis-server && rm -rf /var/lib/apt/lists/* \
    && useradd --system --uid 10001 app
COPY --chmod=755 scripts/entrypoint.sh /app/entrypoint.sh
USER 10001
EXPOSE 8080
ENTRYPOINT ["/app/entrypoint.sh"]
