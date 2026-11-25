package com.cinema.aggregator.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import jakarta.annotation.PostConstruct;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.CreateBucketRequest;
import software.amazon.awssdk.services.s3.model.HeadBucketRequest;
import software.amazon.awssdk.services.s3.model.NoSuchBucketException;
import software.amazon.awssdk.services.s3.model.PutObjectRequest;

import java.net.URI;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;

@Slf4j
@Service
@RequiredArgsConstructor
public class S3ExportService {

    private final JdbcTemplate postgresJdbc;

    @Value("${s3.endpoint}")
    private String endpoint;
    @Value("${s3.region}")
    private String region;
    @Value("${s3.access-key}")
    private String accessKey;
    @Value("${s3.secret-key}")
    private String secretKey;
    @Value("${s3.bucket}")
    private String bucket;

    private S3Client s3Client;
    private final ObjectMapper objectMapper = new ObjectMapper()
            .registerModule(new JavaTimeModule())
            .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS)
            .enable(SerializationFeature.INDENT_OUTPUT);

    @PostConstruct
    public void init() {
        this.s3Client = S3Client.builder()
                .endpointOverride(URI.create(endpoint))
                .region(Region.of(region))
                .credentialsProvider(StaticCredentialsProvider.create(
                        AwsBasicCredentials.create(accessKey, secretKey)))
                .forcePathStyle(true)
                .build();
    }

    public String exportDailyAggregates(LocalDate date) {
        ensureBucketExists();

        List<Map<String, Object>> rows = postgresJdbc.queryForList(
                "SELECT metric_date, metric_name, dimension, metric_value, calculated_at FROM daily_metrics WHERE metric_date = ? ORDER BY metric_name, dimension",
                date
        );

        try {
            String jsonPayload = objectMapper.writeValueAsString(Map.of(
                    "date", date.toString(),
                    "total_metrics", rows.size(),
                    "metrics", rows
            ));

            String objectKey = String.format("daily/%s/aggregates.json", date);

            s3Client.putObject(
                    PutObjectRequest.builder()
                            .bucket(bucket)
                            .key(objectKey)
                            .contentType("application/json")
                            .build(),
                    RequestBody.fromString(jsonPayload)
            );

            log.info("Exported {} metrics for date={} to s3://{}/{}", rows.size(), date, bucket, objectKey);
            return String.format("s3://%s/%s", bucket, objectKey);
        } catch (Exception e) {
            log.error("Failed to export metrics to S3 for date={}: {}", date, e.getMessage());
            throw new RuntimeException("S3 export failed", e);
        }
    }

    private void ensureBucketExists() {
        try {
            s3Client.headBucket(HeadBucketRequest.builder().bucket(bucket).build());
        } catch (NoSuchBucketException e) {
            log.info("Bucket '{}' not found, creating...", bucket);
            s3Client.createBucket(CreateBucketRequest.builder().bucket(bucket).build());
        }
    }
}
