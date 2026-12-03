package com.warehouse.producer.controller;

import com.warehouse.events.OrderItem;
import com.warehouse.events.WarehouseEvent;
import lombok.Data;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.web.bind.annotation.*;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

@Slf4j
@RestController
@RequestMapping("/api/events")
@RequiredArgsConstructor
public class EventController {

    private final KafkaTemplate<String, WarehouseEvent> kafkaTemplate;

    @Value("${app.kafka.topic}")
    private String topic;

    @PostMapping
    public Map<String, Object> sendEvent(@RequestBody EventRequest req) throws Exception {
        String eventId = (req.getEventId() != null && !req.getEventId().isBlank())
                ? req.getEventId()
                : UUID.randomUUID().toString();
        long ts = req.getTimestamp() != null ? req.getTimestamp() : Instant.now().toEpochMilli();

        List<OrderItem> avroItems = null;
        if (req.getItems() != null) {
            avroItems = req.getItems().stream()
                    .map(i -> OrderItem.newBuilder()
                            .setProductId(i.getProductId())
                            .setZoneId(i.getZoneId())
                            .setQuantity(i.getQuantity())
                            .build())
                    .toList();
        }

        WarehouseEvent event = WarehouseEvent.newBuilder()
                .setEventId(eventId)
                .setEventType(req.getEventType())
                .setTimestamp(ts)
                .setProductId(req.getProductId())
                .setZoneId(req.getZoneId())
                .setFromZoneId(req.getFromZoneId())
                .setToZoneId(req.getToZoneId())
                .setQuantity(req.getQuantity())
                .setOrderId(req.getOrderId())
                .setItems(avroItems)
                .setSupplierId(req.getSupplierId()) // null для V1, заполнено для V2
                .build();

        String partitionKey = req.getProductId() != null ? req.getProductId() : eventId;
        kafkaTemplate.send(topic, partitionKey, event).get();
        log.info("Sent event: id={}, type={}", eventId, req.getEventType());

        return Map.of("status", "sent", "event_id", eventId, "event_type", req.getEventType());
    }

    @PostMapping("/demo-scenario")
    public Map<String, Object> runDemoScenario() throws Exception {
        long baseTs = Instant.now().toEpochMilli();
        List<String> sentIds = new ArrayList<>();

        // 1. Приход SKU-001 в ZONE-A (100 шт)
        sentIds.add(sendInternal(WarehouseEvent.newBuilder()
                .setEventId(UUID.randomUUID().toString())
                .setEventType("PRODUCT_RECEIVED")
                .setTimestamp(baseTs + 100)
                .setProductId("SKU-001")
                .setZoneId("ZONE-A")
                .setQuantity(100)
                .build()));

        // 2. Резервирование 30 шт
        sentIds.add(sendInternal(WarehouseEvent.newBuilder()
                .setEventId(UUID.randomUUID().toString())
                .setEventType("PRODUCT_RESERVED")
                .setTimestamp(baseTs + 200)
                .setProductId("SKU-001")
                .setZoneId("ZONE-A")
                .setQuantity(30)
                .build()));

        // 3. Перемещение 20 шт из ZONE-A в ZONE-B
        sentIds.add(sendInternal(WarehouseEvent.newBuilder()
                .setEventId(UUID.randomUUID().toString())
                .setEventType("PRODUCT_MOVED")
                .setTimestamp(baseTs + 300)
                .setProductId("SKU-001")
                .setFromZoneId("ZONE-A")
                .setToZoneId("ZONE-B")
                .setQuantity(20)
                .build()));

        // 4. Создание заказа ORD-100 на 15 шт из ZONE-A
        sentIds.add(sendInternal(WarehouseEvent.newBuilder()
                .setEventId(UUID.randomUUID().toString())
                .setEventType("ORDER_CREATED")
                .setTimestamp(baseTs + 400)
                .setOrderId("ORD-100")
                .setZoneId("ZONE-A")
                .setItems(List.of(OrderItem.newBuilder()
                        .setProductId("SKU-001")
                        .setZoneId("ZONE-A")
                        .setQuantity(15)
                        .build()))
                .build()));

        // Небольшая пауза, чтобы заказ успел сохраниться перед завершением
        Thread.sleep(500);

        // 5. Завершение заказа ORD-100
        sentIds.add(sendInternal(WarehouseEvent.newBuilder()
                .setEventId(UUID.randomUUID().toString())
                .setEventType("ORDER_COMPLETED")
                .setTimestamp(baseTs + 500)
                .setOrderId("ORD-100")
                .build()));

        return Map.of("status", "demo_scenario_sent", "events_count", sentIds.size(), "event_ids", sentIds);
    }

    private String sendInternal(WarehouseEvent event) throws Exception {
        String key = event.getProductId() != null ? event.getProductId() : event.getEventId();
        kafkaTemplate.send(topic, key, event).get();

        return event.getEventId();
    }

    @Data
    public static class EventRequest {
        private String eventId;
        private String eventType;
        private Long timestamp;
        private String productId;
        private String zoneId;
        private String fromZoneId;
        private String toZoneId;
        private Integer quantity;
        private String orderId;
        private List<OrderItemDto> items;
        private String supplierId;
    }

    @Data
    public static class OrderItemDto {
        private String productId;
        private String zoneId;
        private Integer quantity;
    }
}
