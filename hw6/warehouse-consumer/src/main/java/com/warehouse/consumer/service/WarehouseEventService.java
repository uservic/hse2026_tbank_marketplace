package com.warehouse.consumer.service;

import com.datastax.oss.driver.api.core.CqlSession;
import com.datastax.oss.driver.api.core.cql.BatchStatement;
import com.datastax.oss.driver.api.core.cql.BatchStatementBuilder;
import com.datastax.oss.driver.api.core.cql.DefaultBatchType;
import com.datastax.oss.driver.api.core.cql.Row;
import com.datastax.oss.driver.api.core.cql.SimpleStatement;
import com.warehouse.events.OrderItem;
import com.warehouse.events.WarehouseEvent;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.HashMap;
import java.util.Map;

@Slf4j
@Service
@RequiredArgsConstructor
/*
* WarehouseEventService работает с WarehouseEvent и базой Cassandra
 */
public class WarehouseEventService {

    private final CqlSession session;

    public void processEvent(WarehouseEvent event) {
        if (event == null || event.getEventId() == null || event.getEventType() == null) {
            throw new IllegalArgumentException("Event, event_id or event_type is null");
        }

        String eventId = event.getEventId();
        String eventType = event.getEventType();
        Instant eventTs = Instant.ofEpochMilli(event.getTimestamp());

        // Проверка идемпотентности
        Row processedRow = session.execute(
                SimpleStatement.newInstance("SELECT event_id FROM processed_events WHERE event_id = ?", eventId)
        ).one();

        if (processedRow != null) {
            log.info("Duplicate event ignored: event_id={}", eventId);
            return;
        }

        // DefaultBatchType.LOGGED нужен, когда операции затрагивают разные таблицы или разные партиции
        // (как у нас: 3 витрины + processed_events) и важно, чтобы применились либо все изменения, либо ни одно
        BatchStatementBuilder batch = BatchStatement.builder(DefaultBatchType.LOGGED);

        switch (eventType) {
            case "PRODUCT_RECEIVED" -> handleStockDelta(event, eventTs, getPositiveQty(event), 0, batch);
            case "PRODUCT_SHIPPED" -> handleStockDelta(event, eventTs, -getPositiveQty(event), 0, batch);
            case "PRODUCT_RESERVED" -> {
                int qty = getPositiveQty(event);
                handleStockDelta(event, eventTs, -qty, qty, batch);
            }
            case "PRODUCT_RELEASED" -> {
                int qty = getPositiveQty(event);
                handleStockDelta(event, eventTs, qty, -qty, batch);
            }
            case "PRODUCT_MOVED" -> handleProductMoved(event, eventTs, batch);
            case "INVENTORY_COUNTED" -> handleInventoryCounted(event, eventTs, batch);
            case "ORDER_CREATED" -> handleOrderCreated(event, eventTs, batch);
            case "ORDER_COMPLETED" -> handleOrderCompleted(event, eventTs, batch);
            default -> throw new IllegalArgumentException("Unknown event_type: " + eventType);
        }

        // Фиксируем event_id в таблице идемпотентности внутри того же батча
        batch.addStatement(SimpleStatement.newInstance(
                "INSERT INTO processed_events (event_id, event_type, processed_at) VALUES (?, ?, ?)",
                eventId, eventType, Instant.now()
        ));

        session.execute(batch.build());
        log.info("Successfully processed event: id={}, type={}", eventId, eventType);
    }

    private void handleStockDelta(
            WarehouseEvent event,
            Instant eventTs,
            int availDelta,
            int resDelta,
            BatchStatementBuilder batch
    ) {
        String productId = requireText(event.getProductId(), "product_id");
        String zoneId = requireText(event.getZoneId(), "zone_id");
        String supplierId = event.getSupplierId() != null ? event.getSupplierId() : null;

        ZoneStock currentZone = getZoneStock(productId, zoneId);

        // Проверка Out-of-Order
        if (currentZone.lastTs != null && eventTs.isBefore(currentZone.lastTs)) {
            log.warn("Out-of-order event ignored for product={}, zone={}: eventTs={} < lastTs={}",
                    productId, zoneId, eventTs, currentZone.lastTs);
            return;
        }

        int newAvail = currentZone.available + availDelta;
        int newRes = currentZone.reserved + resDelta;

        if (newAvail < 0 || newRes < 0) {
            throw new IllegalStateException(String.format(
                    "Insufficient stock for product=%s in zone=%s (avail: %d -> %d, res: %d -> %d)",
                    productId, zoneId, currentZone.available, newAvail, currentZone.reserved, newRes
            ));
        }

        TotalStock currentTotal = getTotalStock(productId);
        int newTotalAvail = Math.max(0, currentTotal.available + availDelta);
        int newTotalRes = Math.max(0, currentTotal.reserved + resDelta);

        // Сохраняем старый supplier_id, если в V1-событии пришел null
        String effectiveSupplier = (supplierId != null) ? supplierId : currentZone.supplierId;

        addInventoryUpdatesToBatch(
                batch,
                productId,
                zoneId,
                newAvail,
                newRes,
                newTotalAvail,
                newTotalRes,
                effectiveSupplier,
                eventTs
        );
    }

    private void handleProductMoved(WarehouseEvent event, Instant eventTs, BatchStatementBuilder batch) {
        String productId = requireText(event.getProductId(), "product_id");
        String fromZone = requireText(event.getFromZoneId(), "from_zone_id");
        String toZone = requireText(event.getToZoneId(), "to_zone_id");
        int qty = getPositiveQty(event);

        ZoneStock source = getZoneStock(productId, fromZone);
        ZoneStock target = getZoneStock(productId, toZone);

        if ((source.lastTs != null && eventTs.isBefore(source.lastTs)) ||
                (target.lastTs != null && eventTs.isBefore(target.lastTs))) {
            log.warn("Out-of-order PRODUCT_MOVED ignored for product={}", productId);

            return;
        }

        if (source.available < qty) {
            throw new IllegalStateException("Insufficient stock in source zone " + fromZone + " for move");
        }

        int newSourceAvail = source.available - qty;
        int newTargetAvail = target.available + qty;

        // Обновляем зону-источник
        batch.addStatement(SimpleStatement.newInstance(
                "INSERT INTO inventory_by_product_zone (product_id, zone_id, available_quantity, reserved_quantity, supplier_id, last_event_timestamp) VALUES (?, ?, ?, ?, ?, ?)",
                productId, fromZone, newSourceAvail, source.reserved, source.supplierId, eventTs
        ));
        batch.addStatement(SimpleStatement.newInstance(
                "INSERT INTO inventory_by_zone (zone_id, product_id, available_quantity, reserved_quantity, last_event_timestamp) VALUES (?, ?, ?, ?, ?)",
                fromZone, productId, newSourceAvail, source.reserved, eventTs
        ));

        // Обновляем целевую зону (общий остаток по складу не меняется)
        String supplier = event.getSupplierId() != null ? event.getSupplierId() : target.supplierId;
        batch.addStatement(SimpleStatement.newInstance(
                "INSERT INTO inventory_by_product_zone (product_id, zone_id, available_quantity, reserved_quantity, supplier_id, last_event_timestamp) VALUES (?, ?, ?, ?, ?, ?)",
                productId, toZone, newTargetAvail, target.reserved, supplier, eventTs
        ));
        batch.addStatement(SimpleStatement.newInstance(
                "INSERT INTO inventory_by_zone (zone_id, product_id, available_quantity, reserved_quantity, last_event_timestamp) VALUES (?, ?, ?, ?, ?)",
                toZone, productId, newTargetAvail, target.reserved, eventTs
        ));
    }

    private void handleInventoryCounted(WarehouseEvent event, Instant eventTs, BatchStatementBuilder batch) {
        String productId = requireText(event.getProductId(), "product_id");
        String zoneId = requireText(event.getZoneId(), "zone_id");

        if (event.getQuantity() == null || event.getQuantity() < 0) {
            throw new IllegalArgumentException("INVENTORY_COUNTED requires non-negative quantity");
        }
        int countedQty = event.getQuantity();

        ZoneStock currentZone = getZoneStock(productId, zoneId);
        if (currentZone.lastTs != null && eventTs.isBefore(currentZone.lastTs)) {
            log.warn("Out-of-order INVENTORY_COUNTED ignored for product={}, zone={}", productId, zoneId);
            return;
        }

        int diff = countedQty - currentZone.available;
        TotalStock currentTotal = getTotalStock(productId);
        int newTotalAvail = Math.max(0, currentTotal.available + diff);
        String supplier = event.getSupplierId() != null ? event.getSupplierId() : currentZone.supplierId;

        addInventoryUpdatesToBatch(
                batch,
                productId,
                zoneId,
                countedQty,
                currentZone.reserved,
                newTotalAvail,
                currentTotal.reserved,
                supplier,
                eventTs
        );
    }

    private void handleOrderCreated(WarehouseEvent event, Instant eventTs, BatchStatementBuilder batch) {
        String orderId = requireText(event.getOrderId(), "order_id");
        if (event.getItems() == null || event.getItems().isEmpty()) {
            throw new IllegalArgumentException("ORDER_CREATED must contain items");
        }

        Map<String, Integer> orderItemsMap = new HashMap<>();
        String defaultZone = event.getZoneId() != null ? event.getZoneId() : "DEFAULT";

        for (OrderItem item : event.getItems()) {
            String productId = item.getProductId();
            String zoneId = item.getZoneId() != null ? item.getZoneId() : defaultZone;
            int qty = item.getQuantity();

            if (qty <= 0) {
                throw new IllegalArgumentException("Order item quantity must be positive");
            }

            ZoneStock currentZone = getZoneStock(productId, zoneId);
            if (currentZone.available < qty) {
                throw new IllegalStateException("Not enough stock to reserve for order " + orderId + ", product " + productId);
            }

            TotalStock currentTotal = getTotalStock(productId);
            addInventoryUpdatesToBatch(
                    batch,
                    productId,
                    zoneId,
                    currentZone.available - qty,
                    currentZone.reserved + qty,
                    currentTotal.available - qty,
                    currentTotal.reserved + qty,
                    currentZone.supplierId,
                    eventTs
            );
            orderItemsMap.put(productId + ":" + zoneId, qty);
        }

        batch.addStatement(SimpleStatement.newInstance(
                "INSERT INTO orders (order_id, status, items, zone_id, last_event_timestamp) VALUES (?, ?, ?, ?, ?)",
                orderId, "CREATED", orderItemsMap, defaultZone, eventTs
        ));
    }

    private void handleOrderCompleted(WarehouseEvent event, Instant eventTs, BatchStatementBuilder batch) {
        String orderId = requireText(event.getOrderId(), "order_id");
        Row orderRow = session.execute(
                SimpleStatement.newInstance("SELECT status, items FROM orders WHERE order_id = ?", orderId)
        ).one();
        if (orderRow == null) {
            throw new IllegalStateException("Order not found for completion: " + orderId);
        }
        if ("COMPLETED".equals(orderRow.getString("status"))) {
            return;
        }

        Map<String, Integer> items = orderRow.getMap("items", String.class, Integer.class);
        if (items != null) {
            for (Map.Entry<String, Integer> entry : items.entrySet()) {
                String[] parts = entry.getKey().split(":");
                String productId = parts[0];
                String zoneId = parts.length > 1 ? parts[1] : "DEFAULT";
                int qty = entry.getValue();
                ZoneStock currentZone = getZoneStock(productId, zoneId);
                TotalStock currentTotal = getTotalStock(productId);
                int newZoneRes = Math.max(0, currentZone.reserved - qty);
                int newTotalRes = Math.max(0, currentTotal.reserved - qty);
                addInventoryUpdatesToBatch(
                        batch,
                        productId,
                        zoneId,
                        currentZone.available,
                        newZoneRes,
                        currentTotal.available,
                        newTotalRes,
                        currentZone.supplierId,
                        eventTs
                );
            }
        }
        batch.addStatement(SimpleStatement.newInstance(
                "UPDATE orders SET status = ?, last_event_timestamp = ? WHERE order_id = ?",
                "COMPLETED", eventTs, orderId
        ));
    }

    private void addInventoryUpdatesToBatch(
            BatchStatementBuilder batch,
            String productId,
            String zoneId,
            int zoneAvail,
            int zoneRes,
            int totalAvail,
            int totalRes,
            String supplierId,
            Instant eventTs
    ) {
        batch.addStatement(SimpleStatement.newInstance(
                "INSERT INTO inventory_by_product_zone (product_id, zone_id, available_quantity, reserved_quantity, supplier_id, last_event_timestamp) VALUES (?, ?, ?, ?, ?, ?)",
                productId, zoneId, zoneAvail, zoneRes, supplierId, eventTs
        ));
        batch.addStatement(SimpleStatement.newInstance(
                "INSERT INTO inventory_by_product (product_id, total_available, total_reserved, last_event_timestamp) VALUES (?, ?, ?, ?)",
                productId, totalAvail, totalRes, eventTs
        ));
        batch.addStatement(SimpleStatement.newInstance(
                "INSERT INTO inventory_by_zone (zone_id, product_id, available_quantity, reserved_quantity, last_event_timestamp) VALUES (?, ?, ?, ?, ?)",
                zoneId, productId, zoneAvail, zoneRes, eventTs
        ));
    }

    private ZoneStock getZoneStock(String productId, String zoneId) {
        Row row = session.execute(SimpleStatement.newInstance(
                "SELECT available_quantity, reserved_quantity, supplier_id, last_event_timestamp FROM inventory_by_product_zone WHERE product_id = ? AND zone_id = ?",
                productId, zoneId
        )).one();
        if (row == null) {
            return new ZoneStock(0, 0, null, null);
        }

        return new ZoneStock(
                row.getInt("available_quantity"),
                row.getInt("reserved_quantity"),
                row.getString("supplier_id"),
                row.getInstant("last_event_timestamp")
        );
    }

    private TotalStock getTotalStock(String productId) {
        Row row = session.execute(SimpleStatement.newInstance(
                "SELECT total_available, total_reserved FROM inventory_by_product WHERE product_id = ?",
                productId
        )).one();
        if (row == null) {
            return new TotalStock(0, 0);
        }

        return new TotalStock(
                row.getInt("total_available"),
                row.getInt("total_reserved")
        );
    }

    private int getPositiveQty(WarehouseEvent event) {
        if (event.getQuantity() == null || event.getQuantity() <= 0) {
            throw new IllegalArgumentException("Quantity must be strictly positive");
        }

        return event.getQuantity();
    }

    private String requireText(CharSequence val, String fieldName) {
        if (val == null || val.toString().isBlank()) {
            throw new IllegalArgumentException("Required field is missing: " + fieldName);
        }

        return val.toString();
    }

    private record ZoneStock(int available, int reserved, String supplierId, Instant lastTs) {
    }

    private record TotalStock(int available, int reserved) {
    }
}