package com.cinema.aggregator.service;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.retry.annotation.Backoff;
import org.springframework.retry.annotation.Retryable;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.sql.*;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;

@Slf4j
@Service
@RequiredArgsConstructor
public class MetricsAggregationService {

    private final JdbcTemplate postgresJdbc;
    private final S3ExportService s3ExportService;

    @Value("${clickhouse.url}")
    private String chUrl;
    @Value("${clickhouse.user}")
    private String chUser;
    @Value("${clickhouse.password}")
    private String chPassword;

    public record MetricRow(LocalDate date, String name, String dimension, double value) {}

    @Scheduled(cron = "${aggregation.cron}")
    public void scheduledAggregation() {
        LocalDate today = LocalDate.now(ZoneOffset.UTC);
        runAggregationForDate(today);
        runAggregationForDate(today.minusDays(1));
    }

    @Retryable(retryFor = Exception.class, maxAttempts = 3, backoff = @Backoff(delay = 1000, multiplier = 2))
    public String runAggregationForDate(LocalDate targetDate) {
        long startTime = System.currentTimeMillis();
        log.info("Starting aggregation cycle for date={}", targetDate);

        List<MetricRow> results = new ArrayList<>();
        long processedRawEvents = 0;

        try (Connection chConn = DriverManager.getConnection(chUrl, chUser, chPassword)) {
            try (PreparedStatement ps = chConn.prepareStatement(
                    "SELECT count() FROM cinema.movie_events WHERE toDate(timestamp) = ?")) {
                ps.setObject(1, targetDate);
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) processedRawEvents = rs.getLong(1);
                }
            }

            // DAU, Среднее время просмотра и Конверсия из Materialized View
            String mainMetricsSql = """
                SELECT
                    uniqMerge(unique_users) AS dau,
                    sum(started_count) AS total_started,
                    sum(finished_count) AS total_finished,
                    sum(finished_progress_sum) AS total_progress
                FROM cinema.daily_event_aggregates
                WHERE event_date = ?
                """;
            try (PreparedStatement ps = chConn.prepareStatement(mainMetricsSql)) {
                ps.setObject(1, targetDate);
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) {
                        double dau = rs.getDouble("dau");
                        long started = rs.getLong("total_started");
                        long finished = rs.getLong("total_finished");
                        long progressSum = rs.getLong("total_progress");

                        double avgWatchTime = finished > 0 ? (double) progressSum / finished : 0.0;
                        double conversion = started > 0 ? (double) finished / started : 0.0;

                        results.add(new MetricRow(targetDate, "DAU", "ALL", dau));
                        results.add(new MetricRow(targetDate, "AVG_WATCH_TIME_SEC", "ALL", avgWatchTime));
                        results.add(new MetricRow(targetDate, "VIEW_CONVERSION", "ALL", conversion));
                    }
                }
            }

            // Топ фильмов по просмотрам
            String topMoviesSql = """
                SELECT movie_id, sum(started_count) AS views
                FROM cinema.daily_event_aggregates
                WHERE event_date = ?
                GROUP BY movie_id
                ORDER BY views DESC
                LIMIT 5
                """;
            try (PreparedStatement ps = chConn.prepareStatement(topMoviesSql)) {
                ps.setObject(1, targetDate);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        results.add(new MetricRow(
                                targetDate,
                                "TOP_MOVIE_VIEWS",
                                rs.getString("movie_id"),
                                rs.getDouble("views")
                        ));
                    }
                }
            }

            // Retention D1 и D7 для когорты пользователей этого дня
            double retentionD1 = calculateRetention(chConn, targetDate, 1);
            double retentionD7 = calculateRetention(chConn, targetDate, 7);
            results.add(new MetricRow(targetDate, "RETENTION_D1", "ALL", retentionD1));
            results.add(new MetricRow(targetDate, "RETENTION_D7", "ALL", retentionD7));
        } catch (SQLException e) {
            log.error("ClickHouse error during aggregation for date={}: {}", targetDate, e.getMessage());
            throw new RuntimeException(e);
        }

        upsertMetricsToPostgres(results);
        String s3Path = s3ExportService.exportDailyAggregates(targetDate);

        long durationSec = (System.currentTimeMillis() - startTime) / 1000;
        log.info("Цикл завершён для date={}, обработано {} записей за {} сек (сохранено {} агрегатов, S3={})",
                targetDate, processedRawEvents, durationSec, results.size(), s3Path);
        return s3Path;
    }

    private double calculateRetention(Connection chConn, LocalDate cohortDate, int dayOffset) throws SQLException {
        String retentionSql = """
            WITH cohort AS (
                SELECT user_id
                FROM cinema.user_first_activity FINAL
                WHERE first_date = ?
            )
            SELECT
                countDistinct(c.user_id) AS cohort_size,
                countDistinctIf(a.user_id, a.active_date = addDays(?, ?)) AS returned_users
            FROM cohort AS c
            LEFT JOIN (
                SELECT user_id, active_date
                FROM cinema.user_daily_activity FINAL
            ) AS a ON c.user_id = a.user_id
            """;
        try (PreparedStatement ps = chConn.prepareStatement(retentionSql)) {
            ps.setObject(1, cohortDate);
            ps.setObject(2, cohortDate);
            ps.setInt(3, dayOffset);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    long cohortSize = rs.getLong("cohort_size");
                    long returned = rs.getLong("returned_users");
                    return cohortSize > 0 ? (double) returned / cohortSize : 0.0;
                }
            }
        }
        return 0.0;
    }

    private void upsertMetricsToPostgres(List<MetricRow> metrics) {
        String upsertSql = """
            INSERT INTO daily_metrics (metric_date, metric_name, dimension, metric_value, calculated_at)
            VALUES (?, ?, ?, ?, NOW())
            ON CONFLICT (metric_date, metric_name, dimension)
            DO UPDATE SET
                metric_value = EXCLUDED.metric_value,
                calculated_at = NOW()
            """;
        postgresJdbc.batchUpdate(upsertSql, metrics, metrics.size(), (ps, m) -> {
            ps.setObject(1, m.date());
            ps.setString(2, m.name());
            ps.setString(3, m.dimension());
            ps.setDouble(4, m.value());
        });
    }
}
