# Событийная аналитическая платформа онлайн-кинотеатра

End-to-end потоковый и батчевый конвейер обработки пользовательских событий просмотра фильмов:
**Java Producer → Protobuf / Schema Registry → Apache Kafka (2 брокера) → ClickHouse (Kafka Engine + Materialized Views) → Aggregation Service → PostgreSQL & MinIO (S3) + Grafana**.

---

## 1. Архитектура системы

```text
+-----------------------+      Protobuf       +-----------------------------------+

|    movie-producer     | ------------------> |     Apache Kafka (KRaft Cluster)  |
| (Java 21/Spring Boot) |   key = user_id     |  2 Brokers | 3 Partitions | RF=2  |
+-----------------------+                     +-----------------+-----------------+

            |                                                   |
            v                                                   v
+-----------------------+                     +-----------------------------------+

|    Schema Registry    |                     |            ClickHouse             |
| (.proto contract v1)  |                     |  - Kafka Engine (3 consumers)     |
+-----------------------+                     |  - MergeTree (raw events, daily)  |

                                              |  - Materialized Views (aggregates)|
                                              +--------+-----------------+--------+

                                                       |                 |
                             SQL (AggregatingMergeTree)|                 | Native DS
                                                       v                 v
+-----------------------+      UPSERT         +-----------------+  +--------------+

|      PostgreSQL       | <------------------ |   aggregation   |  |   Grafana    |
|    (daily_metrics)    |                     |     service     |  | (Heatmap &   |
+-----------------------+                     +--------+--------+  |  Dashboards) |
                                                       |           +--------------+
                                                       | S3 API (JSON)
                                                       v
                                              +-----------------+

                                              |   MinIO (S3)    |
                                              | movie-analytics |
                                              +-----------------+
```

---

## 2. Ключевые архитектурные решения

### Выбор ключа партиционирования в Kafka (`user_id` вместо `movie_id`)
* **Сохранение порядка событий в сессии:** Действия одного пользователя (`VIEW_STARTED` → `VIEW_PAUSED` → `VIEW_RESUMED` → `VIEW_FINISHED` / `LIKED`) связаны причинно-следственной цепочкой. При использовании `user_id` в качестве ключа все события пользователя попадают в одну и ту же партицию, что гарантирует их строгую последовательную обработку.
* **Защита от перекоса партиций (Hot Partition):** Поле `user_id` имеет высокую кардинальность и равномерно распределяет нагрузку между 3 партициями. При выборе `movie_id` выход популярной премьеры перегрузил бы одну конкретную партицию и её консьюмера.

### Проектирование хранения в ClickHouse
* **Сырые события (`cinema.movie_events`):** Движок `MergeTree`, партиционирование по дням (`PARTITION BY toYYYYMMDD(timestamp)`) для быстрого отсечения старых периодов и построения дневных когорт. Ключ сортировки `ORDER BY (toDate(timestamp), event_type, user_id, timestamp)` оптимизирует фильтрацию по дате и типу события (`VIEW_STARTED`, `VIEW_FINISHED`).
* **Потоковая предагрегация (`Materialized Views`):**
    * `daily_event_aggregates` (`AggregatingMergeTree`) — инкрементально считает `uniqState(user_id)` для DAU, количество запусков/досмотров и суммарное время просмотра.
    * `user_first_activity` и `user_daily_activity` — фиксируют дату первого визита пользователя и дни возвратов для мгновенного расчёта Retention D1 / D7.

### Отказоустойчивость и идемпотентность
* **Kafka-кластер:** 2 брокера в режиме KRaft (`kafka-1`, `kafka-2`), топик `movie-events` имеет 3 партиции и `replication.factor = 2`. Продюсер настроен с `acks = all`, `enable.idempotence = true` и экспоненциальным backoff при ретраях.
* **PostgreSQL:** Таблица `daily_metrics` защищена уникальным ограничением `UNIQUE (metric_date, metric_name, dimension)`. Повторный запуск агрегации за ту же дату выполняет `INSERT ... ON CONFLICT DO UPDATE` (идемпотентный `UPSERT`) без дублирования строк.

---

## 3. Быстрый запуск

Вся инфраструктура и микросервисы поднимаются одной командой из корня директории `online-cinema-analytics`:

```bash
docker-compose up --build -d
```

### Доступные сервисы и порты

| Сервис | URL / Порт | Учетные данные | Назначение |
| :--- | :--- | :--- | :--- |
| **Movie Producer API** | `http://localhost:8080` | — | Приём событий (`POST /api/v1/events`) + фоновый генератор |
| **Aggregation Service** | `http://localhost:8082` | — | Расчёт метрик, запись в PostgreSQL и экспорт в S3 (`POST /api/v1/aggregate`) |
| **Grafana** | `http://localhost:3000` | `admin` / `admin` | Дашборд `Online Cinema / Online Cinema Analytics` (Retention Heatmap, DAU, Top Movies) |
| **MinIO Console (S3)** | `http://localhost:9001` | `minioadmin` / `minioadmin` | Бакет `movie-analytics` с ежедневными выгрузками `daily/YYYY-MM-DD/aggregates.json` |
| **Schema Registry** | `http://localhost:8081` | — | Реестр Protobuf-схемы `movie-events-value` |
| **ClickHouse** | `localhost:8123` / `9000` | `default` / *(пусто)* | Сырые события и материализованные витрины (`cinema`) |
| **PostgreSQL** | `localhost:5432` | `cinema` / `cinema_password` | Итоговые дневные агрегаты (`cinema_analytics.daily_metrics`) |
| **Kafka Brokers** | `localhost:9092,9093` | — | Кластер из 2 брокеров KRaft |

---

## 4. Примеры проверки работы

### Отправка пользовательского события вручную
```bash
curl -X POST http://localhost:8080/api/v1/events \
  -H "Content-Type: application/json" \
  -d '{
    "userId": "user-42",
    "movieId": "movie-101",
    "eventType": "VIEW_FINISHED",
    "timestamp": "2026-11-25T19:00:00Z",
    "deviceType": "TV",
    "sessionId": "session-1001",
    "progressSeconds": 5400
  }'
```

### Ручной запуск расчёта агрегатов и экспорта в S3 за выбранную дату
```bash
curl -X POST "http://localhost:8082/api/v1/aggregate?date=2026-11-25"
```

### Проверка итоговых витрин в PostgreSQL
```bash
docker exec postgres psql -U cinema -d cinema_analytics \
  -c "SELECT metric_date, metric_name, dimension, round(metric_value::numeric, 2) AS value FROM daily_metrics ORDER BY metric_date DESC, metric_name;"
```

### Запуск интеграционного теста (Producer → Kafka → ClickHouse)
При запущенном `docker-compose` выполните в папке `movie-producer`:
```bash
cd movie-producer
gradle test
```
