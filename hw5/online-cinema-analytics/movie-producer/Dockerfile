FROM gradle:8.8-jdk21 AS build
WORKDIR /app
COPY movie-producer/settings.gradle.kts /app/movie-producer/settings.gradle.kts
COPY movie-producer/build.gradle.kts /app/movie-producer/build.gradle.kts
COPY movie-producer/src /app/movie-producer/src
COPY schemas /app/movie-producer/src/main/proto
WORKDIR /app/movie-producer
RUN gradle bootJar --no-daemon

FROM eclipse-temurin:21-jre-alpine
RUN apk add --no-cache curl
WORKDIR /app
COPY --from=build /app/movie-producer/build/libs/movie-producer-1.0.0.jar app.jar
ENTRYPOINT ["java", "-jar", "app.jar"]
