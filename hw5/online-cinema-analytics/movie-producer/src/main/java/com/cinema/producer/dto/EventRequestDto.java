package com.cinema.producer.dto;

import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import lombok.Data;
import java.time.Instant;
import java.util.UUID;

@Data
public class EventRequestDto {
    private UUID eventId; // Если не передан — сгенерируем сами

    @NotBlank(message = "user_id is required")
    private String userId;

    @NotBlank(message = "movie_id is required")
    private String movieId;

    @NotBlank(message = "event_type is required")
    private String eventType; // VIEW_STARTED, VIEW_FINISHED, VIEW_PAUSED, VIEW_RESUMED, LIKED, SEARCHED

    @NotNull(message = "timestamp is required (ISO-8601 UTC)")
    private Instant timestamp;

    @NotBlank(message = "device_type is required")
    private String deviceType; // MOBILE, DESKTOP, TV, TABLET

    @NotBlank(message = "session_id is required")
    private String sessionId;

    @NotNull(message = "progress_seconds is required")
    @Min(value = 0, message = "progress_seconds must be >= 0")
    private Integer progressSeconds;
}
