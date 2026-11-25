FROM gradle:8.8-jdk21 AS build
WORKDIR /app
COPY aggregation-service/settings.gradle.kts /app/settings.gradle.kts
COPY aggregation-service/build.gradle.kts /app/build.gradle.kts
COPY aggregation-service/src /app/src
RUN gradle bootJar --no-daemon

FROM eclipse-temurin:21-jre-alpine
RUN apk add --no-cache curl
WORKDIR /app
COPY --from=build /app/build/libs/aggregation-service-1.0.0.jar app.jar
ENTRYPOINT ["java", "-jar", "app.jar"]
