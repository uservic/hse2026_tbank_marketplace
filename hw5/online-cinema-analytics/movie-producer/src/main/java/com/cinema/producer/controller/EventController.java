package com.cinema.producer.controller;

import com.cinema.producer.dto.EventRequestDto;
import com.cinema.producer.service.EventProducerService;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.*;

import java.util.Map;
import java.util.UUID;

@RestController
@RequestMapping("/api/v1/events")
@RequiredArgsConstructor
public class EventController {

    private final EventProducerService producerService;

    @PostMapping
    public ResponseEntity<Map<String, Object>> publishEvent(@Valid @RequestBody EventRequestDto request) {
        UUID eventId = producerService.validateAndSend(request);
        return ResponseEntity.status(HttpStatus.ACCEPTED)
                .body(Map.of("event_id", eventId.toString(), "status", "ACCEPTED"));
    }

    @ExceptionHandler({IllegalArgumentException.class, MethodArgumentNotValidException.class})
    public ResponseEntity<Map<String, String>> handleValidationException(Exception ex) {
        return ResponseEntity.badRequest().body(Map.of("error", ex.getMessage()));
    }
}
