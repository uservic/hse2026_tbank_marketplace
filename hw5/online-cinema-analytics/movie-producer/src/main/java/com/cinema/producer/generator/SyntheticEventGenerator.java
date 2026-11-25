package com.cinema.producer.generator;

import com.cinema.events.proto.DeviceType;
import com.cinema.events.proto.EventType;
import com.cinema.events.proto.MovieEvent;
import com.cinema.producer.service.EventProducerService;
import jakarta.annotation.PostConstruct;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Random;
import java.util.UUID;

@Slf4j
@Component
@RequiredArgsConstructor
@ConditionalOnProperty(name = "app.generator.enabled", havingValue = "true")
public class SyntheticEventGenerator {

    private final EventProducerService producerService;
    private final Random random = new Random();

    private static final List<String> MOVIES = List.of("movie-101", "movie-102", "movie-103", "movie-104", "movie-105");
    private static final DeviceType[] DEVICES = {DeviceType.MOBILE, DeviceType.DESKTOP, DeviceType.TV, DeviceType.TABLET};

    @PostConstruct
    public void seedHistoricalData() {
        log.info("Seeding historical sessions for the last 8 days for Retention & DAU analytics...");
        Instant now = Instant.now();
        for (int daysAgo = 8; daysAgo >= 1; daysAgo--) {
            Instant dayTs = now.minus(daysAgo, ChronoUnit.DAYS);
            for (int u = 1; u <= 15; u++) {
                // Часть пользователей возвращается в последующие дни (для Retention D1/D7)
                if (random.nextDouble() < 0.65) {
                    generateUserSession("user-" + u, dayTs);
                }
            }
        }
    }

    @Scheduled(fixedRateString = "${app.generator.rate-ms:10000}")
    public void generateLiveSession() {
        String userId = "user-" + (random.nextInt(30) + 1);
        generateUserSession(userId, Instant.now());
    }

    private void generateUserSession(String userId, Instant baseTime) {
        String movieId = MOVIES.get(random.nextInt(MOVIES.size()));
        DeviceType device = DEVICES[random.nextInt(DEVICES.length)];
        String sessionId = UUID.randomUUID().toString();
        int progress = 0;

        // 1. Всегда начинаем с VIEW_STARTED
        send(userId, movieId, EventType.VIEW_STARTED, baseTime, device, sessionId, progress);

        // 2. Опционально пауза и продолжение с ростом progress_seconds
        if (random.nextBoolean()) {
            progress += 300 + random.nextInt(600);
            send(userId, movieId, EventType.VIEW_PAUSED, baseTime.plusSeconds(progress), device, sessionId, progress);
            send(userId, movieId, EventType.VIEW_RESUMED, baseTime.plusSeconds(progress + 30), device, sessionId, progress);
        }

        // 3. С вероятностью 60% пользователь досматривает фильм до конца
        if (random.nextDouble() < 0.6) {
            progress += 1800 + random.nextInt(3600);
            send(userId, movieId, EventType.VIEW_FINISHED, baseTime.plusSeconds(progress), device, sessionId, progress);

            if (random.nextDouble() < 0.4) {
                send(userId, movieId, EventType.LIKED, baseTime.plusSeconds(progress + 5), device, sessionId, progress);
            }
        }
    }

    private void send(String userId, String movieId, EventType type, Instant ts, DeviceType device, String sessionId, int progress) {
        MovieEvent event = MovieEvent.newBuilder()
                .setEventId(UUID.randomUUID().toString())
                .setUserId(userId)
                .setMovieId(movieId)
                .setEventType(type)
                .setTimestamp(ts.toEpochMilli())
                .setDeviceType(device)
                .setSessionId(sessionId)
                .setProgressSeconds(progress)
                .build();
        producerService.sendProtoEvent(event);
    }
}
