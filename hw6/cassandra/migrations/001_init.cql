CREATE KEYSPACE IF NOT EXISTS warehouse
WITH replication = {
    'class': 'NetworkTopologyStrategy',
    'datacenter1': 3
};

-- Остатки товара в конкретной зоне
-- Под какой запрос?: SELECT * FROM inventory_by_product_zone WHERE product_id = ? AND zone_id = ?
CREATE TABLE IF NOT EXISTS warehouse.inventory_by_product_zone (
    product_id text,
    zone_id text,
    available_quantity int,
    reserved_quantity int,
    last_event_timestamp timestamp,
    PRIMARY KEY ((product_id, zone_id))
);

-- Агрегированные остатки товара по всем зонам
-- Под какой запрос: SELECT * FROM inventory_by_product WHERE product_id = ?
CREATE TABLE IF NOT EXISTS warehouse.inventory_by_product (
    product_id text,
    total_available int,
    total_reserved int,
    last_event_timestamp timestamp,
    PRIMARY KEY ((product_id))
);

-- Все товары в конкретной зоне
-- Под какой запрос: SELECT * FROM inventory_by_zone WHERE zone_id = ?
CREATE TABLE IF NOT EXISTS warehouse.inventory_by_zone (
    zone_id text,
    product_id text,
    available_quantity int,
    reserved_quantity int,
    last_event_timestamp timestamp,
    PRIMARY KEY ((zone_id), product_id)
) WITH CLUSTERING ORDER BY (product_id ASC);

-- Заказы (для ORDER_CREATED и ORDER_COMPLETED)
-- Под какой запрос: SELECT * FROM warehouse.orders WHERE order_id = ?
CREATE TABLE IF NOT EXISTS warehouse.orders (
    order_id text,
    status text,
    items map<text, int>,
    zone_id text,
    last_event_timestamp timestamp,
    PRIMARY KEY ((order_id))
);

-- Таблица идемпотентности
-- Под какой запрос: SELECT event_id FROM processed_events WHERE event_id = ?
CREATE TABLE IF NOT EXISTS warehouse.processed_events (
    event_id text,
    event_type text,
    processed_at timestamp,
    PRIMARY KEY ((event_id))
);
