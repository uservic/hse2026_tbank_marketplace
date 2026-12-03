# Smart Warehouse: Event-Driven State Management with Apache Cassandra

Система управления складскими остатками в реальном времени, построенная на событийно-ориентированной архитектуре (**Apache Kafka** + **Apicurio Schema Registry (Avro)** + **Apache Cassandra** + **Prometheus & Grafana**).

---

## 1. Архитектура и компоненты

* **`kafka` (`apache/kafka:3.8.0`)** — брокер сообщений в режиме KRaft (топики `warehouse-events` и `warehouse-events-dlq`).
* **`schema-registry` (`apicurio/apicurio-registry-mem:2.6.2.Final`)** — реестр Avro-схем с проверкой обратной совместимости (`BACKWARD`).
* **`cassandra-1`, `cassandra-2`, `cassandra-3` (`cassandra:4.1`)** — отказоустойчивый кластер Cassandra из 3 узлов (`datacenter1`, `NetworkTopologyStrategy`, `replication_factor = 3`).
* **`cassandra-init`** — контейнер автомиграций, накатывающий CQL-скрипты из `cassandra/migrations/` при старте.
* **`wms-producer` (порт `8082`)** — REST-сервис на Java 21 / Spring Boot 3 для генерации складских событий (V1, V2, E2E-сценарии).
* **`warehouse-consumer` (порт `8080`)** — сервис обработки событий: идемпотентность, защита от out-of-order, батч-обновление витрин Cassandra, отправка ошибок в DLQ, эндпоинты `/health` и `/metrics`.
* **`prometheus` (порт `9090`) & `grafana` (порт `3000`)** — мониторинг throughput, ошибок DLQ, latency и `consumer_lag` с настроенными алертами.

---

## 2. Быстрый запуск

Из директории `hw6` выполните:

```bash
docker-compose up --build -d
```

Проверка готовности всех сервисов:
```bash
docker ps
curl http://localhost:8080/health
docker exec cassandra-1 nodetool status
```

* **Producer API:** `http://localhost:8082`
* **Consumer Health & Metrics:** `http://localhost:8080/health`, `http://localhost:8080/metrics`
* **Schema Registry API:** `http://localhost:8081/apis/registry/v2/groups/default/artifacts/warehouse-events-value/versions`
* **Prometheus:** `http://localhost:9090`
* **Grafana:** `http://localhost:3000` (логин/пароль: `admin` / `admin`, дашборд *Smart Warehouse - Kafka & Cassandra Metrics* загружается автоматически).

---

## 3. Проектирование модели данных Cassandra (Query-Driven Design)

В Apache Cassandra отсутствуют `JOIN` и эффективная фильтрация по неключевым полям, поэтому схема спроектирована строго **под целевые запросы** с денормализацией данных.

| Таблица | Целевой запрос | Primary Key | Обоснование выбора ключей |
| :--- | :--- | :--- | :--- |
| **`inventory_by_product_zone`** | `WHERE product_id = ? AND zone_id = ?` | `((product_id, zone_id))` | Составной **Partition Key** обеспечивает поиск за O(1) и равномерно распределяет пары `(товар, зона)` по всем узлам кольца, предотвращая «горячие партиции». Кластерный ключ не нужен, так как пара уникально определяет 1 строку. |
| **`inventory_by_product`** | `WHERE product_id = ?` | `((product_id))` | Агрегированные остатки по всему складу (`total_available`, `total_reserved`). Избавляет от дорогостоящих `SUM()` по разным партициям. |
| **`inventory_by_zone`** | `WHERE zone_id = ?` | `((zone_id), product_id)` | `zone_id` (**Partition Key**) группирует все товары одной зоны в одну партицию; `product_id` (**Clustering Column**) обеспечивает уникальность строк внутри зоны и автоматическую сортировку. |
| **`orders`** | `WHERE order_id = ?` | `((order_id))` | Сохраняет состав заказа при `ORDER_CREATED`, чтобы корректно списать резерв при получении `ORDER_COMPLETED` по `order_id`. |
| **`processed_events`** | `WHERE event_id = ?` | `((event_id))` | Обеспечивает **идемпотентность** при доставке `at-least-once`: дубликаты с тем же `event_id` отбрасываются до изменения остатков. |

### Защита от Out-of-Order событий
В таблицах остатков хранится `last_event_timestamp`. Если приходит событие с `timestamp < last_event_timestamp`, оно считается устаревшим и игнорируется.

### Консистентность денормализованных таблиц
Обновление `inventory_by_product_zone`, `inventory_by_product`, `inventory_by_zone` и фиксация `event_id` в `processed_events` выполняются в рамках одного `LOGGED BATCH` (`BatchStatement`).

---

## 4. Репликация и уровни согласованности (Consistency Level)

* **Стратегия репликации:** `NetworkTopologyStrategy` с `datacenter1: 3` (`RF = 3`). Каждая партиция целиком хранится на всех 3 узлах кластера.
* **Уровень согласованности приложения:** `LOCAL_QUORUM` (`W = 2`, `R = 2`).
* **Формула строгой согласованности:** `R + W > RF` (`2 + 2 > 3`), что гарантирует чтение самых свежих записанных данных даже при выходе из строя 1 из 3 нод Cassandra.

| Уровень CL | Требует узлов (при RF=3) | Поведение при падении 1 ноды (`cassandra-2` остановлена) |
| :--- | :---: | :--- |
| `ONE` | 1 | Работает с минимальной задержкой, но допускает чтение устаревших данных. |
| `QUORUM` / `LOCAL_QUORUM` | 2 | **Работает штатно** (2 узла в строю), гарантирует строгую согласованность. |
| `ALL` | 3 | **Падает с ошибкой (`UnavailableException`)**, так как 3-й узел недоступен. |

---

## 5. Эволюция схем (Schema Evolution: V1 → V2)

* **V1 (`schemas/warehouse_event_v1.avsc`):** базовые поля складских событий (`event_id`, `event_type`, `timestamp`, `product_id`, `zone_id`, `quantity`, `order_id`, `items`).
* **V2 (`schemas/warehouse_event_v2.avsc`):** добавлено необязательное поле `supplier_id` (`["null", "string"]`, `"default": null`).
* **Совместимость:** в Schema Registry включён режим `BACKWARD`, а в Cassandra выполнена миграция `002_add_supplier_id.cql` (`ALTER TABLE ... ADD supplier_id text`). Старые V1-события записываются с `supplier_id = null`, новые V2-события заполняют идентификатор поставщика.

---

## 6. Пошаговая проверка E2E-сценариев (Windows PowerShell & Bash)

### Сценарий 1: Базовый цикл склада (пункты 1–3)

Пошаговая отправка каждого события и проверка промежуточных остатков товара **`SKU-001`** в Cassandra.

#### Шаг 1. Приход товара (`PRODUCT_RECEIVED`: 100 шт в `ZONE-A`)
```powershell
Invoke-RestMethod -Method Post -Uri "http://localhost:8082/api/events" -ContentType "application/json" -Body '{"eventType":"PRODUCT_RECEIVED","productId":"SKU-001","zoneId":"ZONE-A","quantity":100}'

# Проверка: ZONE-A -> available=100, reserved=0; total_available=100
docker exec cassandra-1 cqlsh -e "SELECT * FROM warehouse.inventory_by_product_zone WHERE product_id='SKU-001' AND zone_id='ZONE-A';"
```

#### Шаг 2. Резервирование (`PRODUCT_RESERVED`: 30 шт в `ZONE-A`)
```powershell
Invoke-RestMethod -Method Post -Uri "http://localhost:8082/api/events" -ContentType "application/json" -Body '{"eventType":"PRODUCT_RESERVED","productId":"SKU-001","zoneId":"ZONE-A","quantity":30}'

# Проверка: ZONE-A -> available=70, reserved=30
docker exec cassandra-1 cqlsh -e "SELECT * FROM warehouse.inventory_by_product_zone WHERE product_id='SKU-001' AND zone_id='ZONE-A';"
```

#### Шаг 3. Перемещение между зонами (`PRODUCT_MOVED`: 20 шт из `ZONE-A` в `ZONE-B`)
```powershell
Invoke-RestMethod -Method Post -Uri "http://localhost:8082/api/events" -ContentType "application/json" -Body '{"eventType":"PRODUCT_MOVED","productId":"SKU-001","fromZoneId":"ZONE-A","toZoneId":"ZONE-B","quantity":20}'

# Проверка: ZONE-A -> available=50, reserved=30; ZONE-B -> available=20, reserved=0
docker exec cassandra-1 cqlsh -e "SELECT * FROM warehouse.inventory_by_product_zone WHERE product_id='SKU-001' AND zone_id IN ('ZONE-A', 'ZONE-B');"
```

#### Шаг 4. Отгрузка товара (`PRODUCT_SHIPPED`: 10 шт из `ZONE-A`)
```powershell
Invoke-RestMethod -Method Post -Uri "http://localhost:8082/api/events" -ContentType "application/json" -Body '{"eventType":"PRODUCT_SHIPPED","productId":"SKU-001","zoneId":"ZONE-A","quantity":10}'

# Проверка: ZONE-A -> available=40, reserved=30; total_available=60 (40+20)
docker exec cassandra-1 cqlsh -e "SELECT * FROM warehouse.inventory_by_product WHERE product_id='SKU-001';"
```

#### Шаг 5. Создание заказа (`ORDER_CREATED`: заказ `ORD-100` на 15 шт из `ZONE-A`)
```powershell
Invoke-RestMethod -Method Post -Uri "http://localhost:8082/api/events" -ContentType "application/json" -Body '{"eventType":"ORDER_CREATED","orderId":"ORD-100","zoneId":"ZONE-A","items":[{"productId":"SKU-001","zoneId":"ZONE-A","quantity":15}]}'

# Проверка: ZONE-A -> available=25 (40-15), reserved=45 (30+15); заказ в статусе CREATED
docker exec cassandra-1 cqlsh -e "SELECT * FROM warehouse.inventory_by_product_zone WHERE product_id='SKU-001' AND zone_id='ZONE-A';"
docker exec cassandra-1 cqlsh -e "SELECT * FROM warehouse.orders WHERE order_id='ORD-100';"
```

#### Шаг 6. Завершение заказа (`ORDER_COMPLETED`: списание резерва по `ORD-100`)
```powershell
Invoke-RestMethod -Method Post -Uri "http://localhost:8082/api/events" -ContentType "application/json" -Body '{"eventType":"ORDER_COMPLETED","orderId":"ORD-100"}'

# Итоговая проверка всех 3 витрин (ZONE-A: 25/30, ZONE-B: 20/0 -> total_available=45, total_reserved=30, статус=COMPLETED):
docker exec cassandra-1 cqlsh -e "SELECT * FROM warehouse.inventory_by_product_zone WHERE product_id='SKU-001' AND zone_id IN ('ZONE-A', 'ZONE-B');"
docker exec cassandra-1 cqlsh -e "SELECT * FROM warehouse.inventory_by_product WHERE product_id='SKU-001';"
docker exec cassandra-1 cqlsh -e "SELECT * FROM warehouse.inventory_by_zone WHERE zone_id='ZONE-A';"
docker exec cassandra-1 cqlsh -e "SELECT * FROM warehouse.orders WHERE order_id='ORD-100';"
```

---


### Сценарий 2: Идемпотентность (пункт 4)
Отправляем событие с фиксированным `eventId = "evt-idem-001"` дважды подряд. Второе событие должно быть проигнорировано, итоговый остаток `SKU-002` останется **`50`** (а не `100`).

**Windows PowerShell:**
```powershell
Invoke-RestMethod -Method Post -Uri "http://localhost:8082/api/events" -ContentType "application/json" -Body '{"eventId":"evt-idem-001","eventType":"PRODUCT_RECEIVED","productId":"SKU-002","zoneId":"ZONE-A","quantity":50}'
Invoke-RestMethod -Method Post -Uri "http://localhost:8082/api/events" -ContentType "application/json" -Body '{"eventId":"evt-idem-001","eventType":"PRODUCT_RECEIVED","productId":"SKU-002","zoneId":"ZONE-A","quantity":50}'

docker exec cassandra-1 cqlsh -e "SELECT * FROM warehouse.inventory_by_product_zone WHERE product_id='SKU-002' AND zone_id='ZONE-A';"
docker exec cassandra-1 cqlsh -e "SELECT * FROM warehouse.inventory_by_product WHERE product_id='SKU-002';"
docker exec cassandra-1 cqlsh -e "SELECT * FROM warehouse.inventory_by_zone WHERE zone_id='ZONE-A' AND product_id='SKU-002';"

```
В логах консьюмера 'Duplicate event ignored: event_id=evt-idem-001':

docker logs hw6-warehouse-consumer --tail 10
---


### Сценарий 3: Консистентность денормализованных таблиц (пункт 5)
После серии операций (приёмка, перемещение между зонами, резервирование) сверяем остатки по всем трём денормализованным таблицам. Сумма по зонам должна строго совпадать с общим остатком в `inventory_by_product` (обеспечивается через `LOGGED BATCH`).

**Windows PowerShell:**
```powershell
# 1. Приход 100 шт в ZONE-A
Invoke-RestMethod -Method Post -Uri "http://localhost:8082/api/events" -ContentType "application/json" -Body '{"eventType":"PRODUCT_RECEIVED","productId":"SKU-003","zoneId":"ZONE-A","quantity":100}'
# 2. Перемещение 40 шт в ZONE-B
Invoke-RestMethod -Method Post -Uri "http://localhost:8082/api/events" -ContentType "application/json" -Body '{"eventType":"PRODUCT_MOVED","productId":"SKU-003","fromZoneId":"ZONE-A","toZoneId":"ZONE-B","quantity":40}'
# 3. Резервирование 15 шт в ZONE-B
Invoke-RestMethod -Method Post -Uri "http://localhost:8082/api/events" -ContentType "application/json" -Body '{"eventType":"PRODUCT_RESERVED","productId":"SKU-003","zoneId":"ZONE-B","quantity":15}'

# Сверка всех трёх витрин (ZONE-A: 60/0, ZONE-B: 25/15 -> Итого: total_available=85, total_reserved=15):
docker exec cassandra-1 cqlsh -e "SELECT * FROM warehouse.inventory_by_product_zone WHERE product_id='SKU-003' AND zone_id IN ('ZONE-A', 'ZONE-B');"
docker exec cassandra-1 cqlsh -e "SELECT * FROM warehouse.inventory_by_zone WHERE zone_id='ZONE-A' AND product_id='SKU-003';"
docker exec cassandra-1 cqlsh -e "SELECT * FROM warehouse.inventory_by_zone WHERE zone_id='ZONE-B' AND product_id='SKU-003';"
docker exec cassandra-1 cqlsh -e "SELECT * FROM warehouse.inventory_by_product WHERE product_id='SKU-003';"
```


### Сценарий 4: События вне порядка / Out-of-Order (пункт 6)
1. Приход 100 шт в 12:00 (`ts = 1700000000000`) -> `available = 100`
2. Отгрузка 20 шт в 12:05 (`ts = 1700000300000`) -> `available = 80`
3. Опоздавшее событие прихода 50 шт за 12:02 (`ts = 1700000120000`) -> игнорируется, остаток остаётся **`80`**.

**Windows PowerShell:**
```powershell
Invoke-RestMethod -Method Post -Uri "http://localhost:8082/api/events" -ContentType "application/json" -Body '{"eventType":"PRODUCT_RECEIVED","productId":"SKU-004","zoneId":"ZONE-A","quantity":100,"timestamp":1700000000000}'
Invoke-RestMethod -Method Post -Uri "http://localhost:8082/api/events" -ContentType "application/json" -Body '{"eventType":"PRODUCT_SHIPPED","productId":"SKU-004","zoneId":"ZONE-A","quantity":20,"timestamp":1700000300000}'
Invoke-RestMethod -Method Post -Uri "http://localhost:8082/api/events" -ContentType "application/json" -Body '{"eventType":"PRODUCT_RECEIVED","productId":"SKU-004","zoneId":"ZONE-A","quantity":50,"timestamp":1700000120000}'

docker exec cassandra-1 cqlsh -e "SELECT * FROM warehouse.inventory_by_product_zone WHERE product_id='SKU-004' AND zone_id='ZONE-A';"
```

---

### Сценарий 5: Dead Letter Queue / DLQ (пункт 7)
Отправляем невалидное событие (`quantity = -5`). Consumer не падает, а отправляет JSON с описанием ошибки в топик `warehouse-events-dlq`.

**Windows PowerShell:**
```powershell
Invoke-RestMethod -Method Post -Uri "http://localhost:8082/api/events" -ContentType "application/json" -Body '{"eventType":"PRODUCT_SHIPPED","productId":"SKU-001","zoneId":"ZONE-A","quantity":-5}'

docker exec hw6-kafka /opt/kafka/bin/kafka-console-consumer.sh --bootstrap-server localhost:9092 --topic warehouse-events-dlq --from-beginning --max-messages 1
```

---

### Сценарий 6: Отказоустойчивость кластера Cassandra (пункт 8)
Останавливаем одну из трёх нод (`cassandra-2`) и проверяем, что запись и чтение с уровнем `LOCAL_QUORUM` продолжают работать, тогда как запрос с `CONSISTENCY ALL` падает с ошибкой.

**Windows PowerShell:**
```powershell
docker stop cassandra-2
docker exec cassandra-1 nodetool status

# Запись при 1 упавшей ноде (проходит успешно):
Invoke-RestMethod -Method Post -Uri "http://localhost:8082/api/events" -ContentType "application/json" -Body '{"eventType":"PRODUCT_RECEIVED","productId":"SKU-006","zoneId":"ZONE-A","quantity":200}'

# Сравнение QUORUM (работает запись при RF=3 и QUORUM 2х живых узлов) и ALL (ошибка UnavailableException):
docker exec cassandra-1 cqlsh -e "CONSISTENCY QUORUM; SELECT * FROM warehouse.inventory_by_product WHERE product_id='SKU-006';"
docker exec cassandra-1 cqlsh -e "CONSISTENCY ALL; SELECT * FROM warehouse.inventory_by_product WHERE product_id='SKU-006';"

# Возвращаем ноду в кластер:
docker start cassandra-2

docker exec cassandra-1 cqlsh -e "CONSISTENCY ALL; SELECT * FROM warehouse.inventory_by_product WHERE product_id='SKU-006';"
```

---

### Сценарий 7: Мониторинг и Consumer Lag (пункт 9)
* Health-check: `http://localhost:8080/health`
* Метрики Prometheus: `http://localhost:8080/metrics`
* Grafana дашборд: `http://localhost:3000` (`admin` / `admin`)
* Демонстрация роста `consumer_lag` и срабатывания алерта:
* http://localhost:9090/alerts
  ```powershell
  docker stop hw6-warehouse-consumer
    1..60 | ForEach-Object {
    Invoke-RestMethod -Method Post -Uri "http://localhost:8082/api/events/demo-scenario"
    }
  # Запустить consumer обратно
  docker start hw6-warehouse-consumer
  
  ```

---

### Сценарий 8: Schema Evolution V1 → V2 (пункт 10)
Отправляем событие V1 (без `supplierId`, в базе записывается `null`) и событие V2 (с `supplierId = "SUP-001"`), затем проверяем обе версии схемы в Apicurio Registry.

**Windows PowerShell:**
```powershell
# Событие V1:
Invoke-RestMethod -Method Post -Uri "http://localhost:8082/api/events" -ContentType "application/json" -Body '{"eventType":"PRODUCT_RECEIVED","productId":"SKU-V1","zoneId":"ZONE-A","quantity":10}'

# Событие V2:
Invoke-RestMethod -Method Post -Uri "http://localhost:8082/api/events" -ContentType "application/json" -Body '{"eventType":"PRODUCT_RECEIVED","productId":"SKU-V2","zoneId":"ZONE-A","quantity":25,"supplierId":"SUP-001"}'

# Проверка в Cassandra (у SKU-V1 supplier_id = null, у SKU-V2 supplier_id = SUP-001):
docker exec cassandra-1 cqlsh -e "SELECT product_id, zone_id, available_quantity, supplier_id FROM warehouse.inventory_by_product_zone WHERE product_id IN ('SKU-V1', 'SKU-V2') AND zone_id='ZONE-A';"

# Проверка версий схем в Schema Registry:
(Invoke-RestMethod -Uri "http://localhost:8081/apis/registry/v2/groups/default/artifacts/warehouse-events-value/versions") | ConvertTo-Json -Depth 5
```
