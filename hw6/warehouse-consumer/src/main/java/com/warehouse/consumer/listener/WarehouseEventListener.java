package com.warehouse.consumer.listener;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.warehouse.consumer.service.WarehouseEventService;
import com.warehouse.events.WarehouseEvent;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import lombok.extern.slf4j.Slf4j;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.support.Acknowledgment;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;

@Slf4j
@Component
public class WarehouseEventListener {

    private final WarehouseEventService eventService;
    private final KafkaTemplate<String, String> dlqKafkaTemplate;
    private final String dlqTopic;
    private final MeterRegistry meterRegistry;
    private final Counter dlqCounter;
    private final Timer processingTimer;
    private final ObjectMapper objectMapper = new ObjectMapper();

    public WarehouseEventListener(
            WarehouseEventService eventService,
            KafkaTemplate<String, String> dlqKafkaTemplate,
            @Value("${app.kafka.dlq-topic}") String dlqTopic,
            MeterRegistry meterRegistry) {
        this.eventService = eventService;
        this.dlqKafkaTemplate = dlqKafkaTemplate;
        this.dlqTopic = dlqTopic;
        this.meterRegistry = meterRegistry;
        this.dlqCounter = Counter.builder("warehouse_dlq_events_total")
                .description("Total events sent to DLQ")
                .register(meterRegistry);
        this.processingTimer = Timer.builder("warehouse_event_processing_seconds")
                .description("Time spent processing warehouse events")
                .register(meterRegistry);
    }

    @KafkaListener(topics = "${app.kafka.topic}", containerFactory = "kafkaListenerContainerFactory")
    public void onMessage(ConsumerRecord<String, WarehouseEvent> record, Acknowledgment ack) throws InterruptedException {
        // ловим Consumer Lag
        Thread.sleep(1);
        WarehouseEvent event = record.value();
        String eventType = (event != null && event.getEventType() != null)
                ? event.getEventType()
                : "UNKNOWN";

        try {
            processingTimer.record(() -> {
                try {
                    eventService.processEvent(event);
                } catch (Exception e) {
                    throw new RuntimeException(e);
                }
            });

            Counter.builder("warehouse_events_processed_total")
                    .tag("event_type", eventType)
                    .tag("status", "success")
                    .register(meterRegistry)
                    .increment();

            ack.acknowledge();
        } catch (Exception ex) {
            Throwable cause = ex.getCause() != null ? ex.getCause() : ex;
            log.error("Failed to process event [key={}, offset={}]: {}", record.key(), record.offset(), cause.getMessage());

            sendToDlq(record, cause);

            Counter.builder("warehouse_events_processed_total")
                    .tag("event_type", eventType)
                    .tag("status", "error")
                    .register(meterRegistry)
                    .increment();

            ack.acknowledge();
        }
    }

    private void sendToDlq(ConsumerRecord<String, WarehouseEvent> record, Throwable cause) {
        try {
            Object originalEventObj = null;
            if (record.value() != null) {
                // Avro SpecificRecord.toString() возвращает JSON-представление события
                originalEventObj = objectMapper.readTree(record.value().toString());
            }

            String errorCode = (cause instanceof IllegalArgumentException)
                    ? "VALIDATION_ERROR"
                    : "BUSINESS_RULE_ERROR";

            Map<String, Object> dlqMessage = new LinkedHashMap<>();
            dlqMessage.put("original_event", originalEventObj);
            dlqMessage.put("error_reason", cause.getMessage());
            dlqMessage.put("error_code", errorCode);
            dlqMessage.put("failed_at", Instant.now().toString());
            dlqMessage.put("kafka_metadata", Map.of(
                    "partition", record.partition(),
                    "offset", record.offset()
            ));

            String payload = objectMapper.writeValueAsString(dlqMessage);
            dlqKafkaTemplate.send(dlqTopic, record.key(), payload);
            dlqCounter.increment();
        } catch (Exception serializationEx) {
            log.error("Failed to serialize DLQ payload", serializationEx);
        }
    }
}
