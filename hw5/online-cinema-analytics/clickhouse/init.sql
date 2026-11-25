CREATE DATABASE IF NOT EXISTS cinema;

-- Таблица-консьюмер из Kafka
CREATE TABLE IF NOT EXISTS cinema.movie_events_kafka
(
    event_id UUID,
    user_id String,
    movie_id String,
    event_type Enum8(
        'EVENT_TYPE_UNSPECIFIED' = 0,
        'VIEW_STARTED' = 1,
        'VIEW_FINISHED' = 2,
        'VIEW_PAUSED' = 3,
        'VIEW_RESUMED' = 4,
        'LIKED' = 5,
        'SEARCHED' = 6
    ),
    timestamp Int64,
    device_type Enum8(
        'DEVICE_TYPE_UNSPECIFIED' = 0,
        'MOBILE' = 1,
        'DESKTOP' = 2,
        'TV' = 3,
        'TABLET' = 4
    ),
    session_id String,
    progress_seconds Int32
)
ENGINE = Kafka
SETTINGS
    kafka_broker_list = 'kafka-1:29092,kafka-2:29092',
    kafka_topic_list = 'movie-events',
    kafka_group_name = 'clickhouse-movie-events-consumer',
    kafka_format = 'ProtobufSingle',
    kafka_schema = 'movie_event.proto:MovieEvent',
    kafka_num_consumers = 3;

--  Постоянное хранилище (MergeTree)
-- Партиционирование по дням (toYYYYMMDD) удобно для дневных агрегаций и Retention.
-- Сортировка (event_date, event_type, user_id, timestamp) ускоряет DAU, конверсию и когортный анализ.
CREATE TABLE IF NOT EXISTS cinema.movie_events
(
    event_id UUID,
    user_id String,
    movie_id String,
    event_type Enum8(
        'EVENT_TYPE_UNSPECIFIED' = 0,
        'VIEW_STARTED' = 1,
        'VIEW_FINISHED' = 2,
        'VIEW_PAUSED' = 3,
        'VIEW_RESUMED' = 4,
        'LIKED' = 5,
        'SEARCHED' = 6
    ),
    timestamp DateTime64(3, 'UTC'),
    event_date Date MATERIALIZED toDate(timestamp),
    device_type Enum8(
        'DEVICE_TYPE_UNSPECIFIED' = 0,
        'MOBILE' = 1,
        'DESKTOP' = 2,
        'TV' = 3,
        'TABLET' = 4
    ),
    session_id String,
    progress_seconds Int32
)
ENGINE = MergeTree()
PARTITION BY toYYYYMMDD(timestamp)
ORDER BY (toDate(timestamp), event_type, user_id, timestamp);

--  Materialized View для автоматической перекладки из Kafka в MergeTree
CREATE MATERIALIZED VIEW IF NOT EXISTS cinema.movie_events_mv TO cinema.movie_events AS
SELECT
    event_id,
    user_id,
    movie_id,
    event_type,
    fromUnixTimestamp64Milli(timestamp) AS timestamp,
    device_type,
    session_id,
    progress_seconds
FROM cinema.movie_events_kafka;

-- 1. Материализованная таблица дневных метрик (DAU, просмотры, время просмотра)
CREATE TABLE IF NOT EXISTS cinema.daily_event_aggregates
(
    event_date Date,
    movie_id String,
    device_type Enum8(
        'DEVICE_TYPE_UNSPECIFIED' = 0,
        'MOBILE' = 1,
        'DESKTOP' = 2,
        'TV' = 3,
        'TABLET' = 4
    ),
    unique_users AggregateFunction(uniq, String),
    started_count SimpleAggregateFunction(sum, UInt64),
    finished_count SimpleAggregateFunction(sum, UInt64),
    finished_progress_sum SimpleAggregateFunction(sum, Int64)
)
ENGINE = AggregatingMergeTree()
PARTITION BY toYYYYMM(event_date)
ORDER BY (event_date, movie_id, device_type);

CREATE MATERIALIZED VIEW IF NOT EXISTS cinema.daily_event_aggregates_mv
TO cinema.daily_event_aggregates AS
SELECT
    toDate(timestamp) AS event_date,
    movie_id,
    device_type,
    uniqState(user_id) AS unique_users,
    toUInt64(countIf(event_type = 'VIEW_STARTED')) AS started_count,
    toUInt64(countIf(event_type = 'VIEW_FINISHED')) AS finished_count,
    toInt64(sumIf(progress_seconds, event_type = 'VIEW_FINISHED')) AS finished_progress_sum
FROM cinema.movie_events
GROUP BY event_date, movie_id, device_type;

-- 2. Дата первого визита пользователя (для когорт Retention)
CREATE TABLE IF NOT EXISTS cinema.user_first_activity
(
    user_id String,
    first_date SimpleAggregateFunction(min, Date)
)
ENGINE = AggregatingMergeTree()
ORDER BY user_id;

CREATE MATERIALIZED VIEW IF NOT EXISTS cinema.user_first_activity_mv
TO cinema.user_first_activity AS
SELECT
    user_id,
    min(toDate(timestamp)) AS first_date
FROM cinema.movie_events
WHERE event_type IN ('VIEW_STARTED', 'VIEW_FINISHED')
GROUP BY user_id;

-- 3. Факты дневной активности пользователей (для пересечения когорт D1..D7)
CREATE TABLE IF NOT EXISTS cinema.user_daily_activity
(
    user_id String,
    active_date Date
)
ENGINE = ReplacingMergeTree()
PARTITION BY toYYYYMM(active_date)
ORDER BY (active_date, user_id);

CREATE MATERIALIZED VIEW IF NOT EXISTS cinema.user_daily_activity_mv
TO cinema.user_daily_activity AS
SELECT DISTINCT
    user_id,
    toDate(timestamp) AS active_date
FROM cinema.movie_events
WHERE event_type IN ('VIEW_STARTED', 'VIEW_FINISHED');
