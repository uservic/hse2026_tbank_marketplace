package com.cinema.producer;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"app.generator.enabled=false"})
class PipelineIntegrationTest {

    @Autowired
    private TestRestTemplate restTemplate;

    private final UUID testEventId = UUID.randomUUID();
    private static final String CH_URL = "jdbc:clickhouse://localhost:8123/cinema";

    @AfterEach
    void cleanup() throws Exception {
        try (Connection conn = DriverManager.getConnection(CH_URL, "default", "");
             PreparedStatement ps = conn.prepareStatement("ALTER TABLE cinema.movie_events DELETE WHERE event_id = ? SETTINGS mutations_sync = 1")) {
            ps.setString(1, testEventId.toString());
            ps.executeUpdate();
        }
    }

    @Test
    void shouldPublishEventAndDeliverToClickHouse() throws Exception {
        Map<String, Object> payload = Map.of(
                "eventId", testEventId.toString(),
                "userId", "test-user-999",
                "movieId", "test-movie-777",
                "eventType", "VIEW_FINISHED",
                "timestamp", Instant.now().toString(),
                "deviceType", "TV",
                "sessionId", "test-session-1",
                "progressSeconds", 3600
        );

        ResponseEntity<Map> response = restTemplate.postForEntity("/api/v1/events", payload, Map.class);
        assertEquals(HttpStatus.ACCEPTED, response.getStatusCode());

        // Ждем асинхронной вычитки ClickHouse Kafka Engine (до 10 сек)
        boolean found = false;
        for (int i = 0; i < 20; i++) {
            try (Connection conn = DriverManager.getConnection(CH_URL, "default", "");
                 PreparedStatement ps = conn.prepareStatement("SELECT user_id, movie_id, progress_seconds FROM cinema.movie_events WHERE event_id = ?")) {
                ps.setString(1, testEventId.toString());
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) {
                        assertEquals("test-user-999", rs.getString("user_id"));
                        assertEquals("test-movie-777", rs.getString("movie_id"));
                        assertEquals(3600, rs.getInt("progress_seconds"));
                        found = true;
                        break;
                    }
                }
            }
            Thread.sleep(500);
        }

        assertTrue(found, "Event did not appear in ClickHouse within timeout");
    }
}
