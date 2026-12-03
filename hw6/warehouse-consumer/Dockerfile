FROM eclipse-temurin:21-jdk-alpine AS build
WORKDIR /app
COPY warehouse-consumer/gradlew .
COPY warehouse-consumer/gradle gradle
COPY warehouse-consumer/build.gradle.kts warehouse-consumer/settings.gradle.kts ./
COPY schemas /schemas
COPY warehouse-consumer/src src
RUN chmod +x gradlew && ./gradlew bootJar --no-daemon

FROM eclipse-temurin:21-jre-alpine
WORKDIR /app
COPY --from=build /app/build/libs/*.jar app.jar
EXPOSE 8080
ENTRYPOINT ["java", "-jar", "app.jar"]
