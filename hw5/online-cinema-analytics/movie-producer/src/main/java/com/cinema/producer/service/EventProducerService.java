package com.cinema.producer.service;

import com.cinema.events.proto.DeviceType;
import com.cinema.events.proto.EventType;
import com.cinema.events.proto.MovieEvent;
import com.cinema.producer.dto.EventRequestDto;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.UUID;

@Slf4j
@Service
@RequiredArgsConstructor
public class EventProducerService {

    private final KafkaTemplate<String, byte[]> kafkaTemplate;

    @Value("${app.kafka.topic}")
    private String topic;

    public UUID validateAndSend(EventRequestDto dto) {
        EventType eventType = parseEventType(dto.getEventType());
        DeviceType deviceType = parseDeviceType(dto.getDeviceType());
        UUID eventId = dto.getEventId() != null ? dto.getEventId() : UUID.randomUUID();

        MovieEvent protoEvent = MovieEvent.newBuilder()
                .setEventId(eventId.toString())
                .setUserId(dto.getUserId())
                .setMovieId(dto.getMovieId())
                .setEventType(eventType)
                .setTimestamp(dto.getTimestamp().toEpochMilli())
                .setDeviceType(deviceType)
                .setSessionId(dto.getSessionId())
                .setProgressSeconds(dto.getProgressSeconds())
                .build();

        sendProtoEvent(protoEvent);

        return eventId;
    }

    public void sendProtoEvent(MovieEvent event) {
        /*
         * События одного пользователя в рамках сессии (VIEW_STARTED → VIEW_PAUSED → VIEW_RESUMED → VIEW_FINISHED) имеют
         * строгую причинно-следственную связь и должны обрабатываться последовательно. При ключе user_id все действия
         * пользователя попадают в одну партицию. Кроме того, user_id обладает высокой кардинальностью и равномерно
         * распределяет нагрузку по партициям, тогда как movie_id вызвал бы сильный перекос (Hot Partition) при выходе
         * популярных новинок.
         */
        kafkaTemplate.send(topic, event.getUserId(), event.toByteArray())
                .whenComplete((result, ex) -> {
                    if (ex != null) {
                        log.error("Failed to publish event_id={}, event_type={}, timestamp={}: {}",
                                event.getEventId(), event.getEventType(), Instant.ofEpochMilli(event.getTimestamp()), ex.getMessage());
                    } else {
                        log.info("Published event_id={}, event_type={}, timestamp={} -> partition={}, offset={}",
                                event.getEventId(),
                                event.getEventType(),
                                Instant.ofEpochMilli(event.getTimestamp()),
                                result.getRecordMetadata().partition(),
                                result.getRecordMetadata().offset());
                    }
                });
    }

    private EventType parseEventType(String raw) {
        try {
            EventType type = EventType.valueOf(raw.toUpperCase());
            if (type == EventType.EVENT_TYPE_UNSPECIFIED) {
                throw new IllegalArgumentException("Invalid event_type: " + raw);
            }
            return type;
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("Unsupported event_type: " + raw);
        }
    }

    private DeviceType parseDeviceType(String raw) {
        try {
            DeviceType type = DeviceType.valueOf(raw.toUpperCase());
            if (type == DeviceType.DEVICE_TYPE_UNSPECIFIED) {
                throw new IllegalArgumentException("Invalid device_type: " + raw);
            }
            return type;
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("Unsupported device_type: " + raw);
        }
    }
}
