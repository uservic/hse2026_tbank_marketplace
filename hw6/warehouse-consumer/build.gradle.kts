plugins {
    java
    id("org.springframework.boot") version "3.3.2"
    id("io.spring.dependency-management") version "1.1.6"
    id("com.github.davidmc24.gradle.plugin.avro") version "1.9.1"
}

group = "com.warehouse"
version = "1.0.0"

java {
    toolchain {
        languageVersion = JavaLanguageVersion.of(21)
    }
}

repositories {
    mavenCentral()
}

dependencies {
    implementation("org.springframework.boot:spring-boot-starter-web")
    implementation("org.springframework.boot:spring-boot-starter-actuator")
    implementation("org.springframework.kafka:spring-kafka")

    // DataStax Java Driver для Cassandra
    implementation("com.datastax.oss:java-driver-core:4.17.0")

    // Avro + Apicurio Registry SerDes
    implementation("org.apache.avro:avro:1.11.4")
    implementation("io.apicurio:apicurio-registry-serdes-avro-serde:2.6.2.Final")

    // Метрики для Prometheus
    implementation("io.micrometer:micrometer-registry-prometheus")

    compileOnly("org.projectlombok:lombok")
    annotationProcessor("org.projectlombok:lombok")
}

avro {
    setCreateSetters(true)
    setFieldVisibility("PRIVATE")
}

tasks.named<com.github.davidmc24.gradle.plugin.avro.GenerateAvroJavaTask>("generateAvroJava") {
    setSource(file("../schemas/warehouse_event_v2.avsc"))
    include("warehouse_event_v2.avsc")
}
