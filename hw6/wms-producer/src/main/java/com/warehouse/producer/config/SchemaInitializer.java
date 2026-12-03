package com.warehouse.producer.config;

import jakarta.annotation.PostConstruct;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestTemplate;

import java.nio.file.Files;
import java.nio.file.Path;

@Slf4j
@Component
/**
 * Инициализатор схем в Apicurio Schema Registry при старте продюсера.
 *
 * Решает задачу демонстрации эволюции схем (Schema Evolution):
 * поскольку сам продюсер скомпилирован из актуальной V2-схемы, при обычной авторегистрации
 * в реестр попала бы только вторая версия. Данный компонент с механизмом повторных попыток
 * (retry на случай, если реестр ещё поднимается) программно выстраивает полную историю версий
 * артефакта {@code <topic>-value}:
 * <ol>
 *   <li>Регистрирует базовую схему V1 ({@code warehouse_event_v1.avsc}).</li>
 *   <li>Включает правило проверки обратной совместимости ({@code BACKWARD}),
 *       гарантирующее, что консьюмер с новой схемой сможет читать старые V1-события.</li>
 *   <li>Регистрирует обновлённую схему V2 ({@code warehouse_event_v2.avsc}) с новым полем {@code supplier_id}.</li>
 * </ol>
 */
public class SchemaInitializer {

    @Value("${app.kafka.schema-registry-url}")
    private String registryUrl;

    @Value("${app.kafka.topic}")
    private String topic;

    @PostConstruct
    public void registerSchemas() {
        RestTemplate rest = new RestTemplate();
        String artifactId = topic + "-value";
        String baseUrl = registryUrl + "/groups/default/artifacts";

        for (int attempt = 1; attempt <= 5; attempt++) {
            try {
                String v1Schema = Files.readString(Path.of("/schemas/warehouse_event_v1.avsc"));
                String v2Schema = Files.readString(Path.of("/schemas/warehouse_event_v2.avsc"));

                HttpHeaders headers = new HttpHeaders();
                headers.setContentType(MediaType.APPLICATION_JSON);
                headers.set("X-Registry-ArtifactId", artifactId);
                headers.set("X-Registry-ArtifactType", "AVRO");

                // Регистрируем V1
                rest.postForEntity(baseUrl + "?ifExists=RETURN", new HttpEntity<>(v1Schema, headers), String.class);

                // Включаем проверку совместимости BACKWARD
                try {
                    rest.postForEntity(
                            baseUrl + "/" + artifactId + "/rules",
                            new HttpEntity<>("{\"type\":\"BACKWARD\",\"config\":\"BACKWARD\"}", headers),
                            String.class
                    );
                } catch (Exception ignored) {
                    // Правило уже может быть установлено
                }

                // Регистрируем V2 как новую версию
                rest.postForEntity(
                        baseUrl + "/" + artifactId + "/versions?ifExists=RETURN",
                        new HttpEntity<>(v2Schema, headers),
                        String.class
                );
                log.info("Successfully registered V1 and V2 Avro schemas in Schema Registry for artifact: {}", artifactId);

                return;
            } catch (Exception e) {
                log.warn("Attempt {}/5 to register schemas failed: {}", attempt, e.getMessage());
                try {
                    Thread.sleep(2000);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();

                    return;
                }
            }
        }
    }
}
