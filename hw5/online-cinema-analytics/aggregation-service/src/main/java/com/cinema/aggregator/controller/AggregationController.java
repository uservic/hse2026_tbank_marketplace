package com.cinema.aggregator.controller;

import com.cinema.aggregator.service.MetricsAggregationService;
import lombok.RequiredArgsConstructor;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.Map;

@RestController
@RequestMapping("/api/v1/aggregate")
@RequiredArgsConstructor
public class AggregationController {

    private final MetricsAggregationService aggregationService;

    @PostMapping
    public ResponseEntity<Map<String, Object>> triggerAggregation(
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate date) {
        LocalDate target = date != null ? date : LocalDate.now(ZoneOffset.UTC);
        String s3Path = aggregationService.runAggregationForDate(target);
        return ResponseEntity.ok(Map.of(
                "status", "COMPLETED",
                "date", target.toString(),
                "s3_export_path", s3Path
        ));
    }
}
