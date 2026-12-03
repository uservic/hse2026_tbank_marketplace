FROM eclipse-temurin:21-jdk-alpine AS build
WORKDIR /app
COPY wms-producer/gradlew .
COPY wms-producer/gradle gradle
COPY wms-producer/build.gradle.kts wms-producer/settings.gradle.kts ./
COPY schemas /schemas
COPY wms-producer/src src
RUN chmod +x gradlew && ./gradlew bootJar --no-daemon

FROM eclipse-temurin:21-jre-alpine
WORKDIR /app
COPY --from=build /app/build/libs/*.jar app.jar
COPY --from=build /schemas /schemas
EXPOSE 8080
ENTRYPOINT ["java", "-jar", "app.jar"]
