package com.warehouse.consumer.config;

import com.datastax.oss.driver.api.core.CqlSession;
import com.datastax.oss.driver.api.core.config.DefaultDriverOption;
import com.datastax.oss.driver.api.core.config.DriverConfigLoader;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.actuate.health.Health;
import org.springframework.boot.actuate.health.HealthIndicator;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.net.InetSocketAddress;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;

@Configuration
public class CassandraConfig {

    @Value("${app.cassandra.contact-points}")
    private String contactPoints;

    @Value("${app.cassandra.local-datacenter}")
    private String localDatacenter;

    @Value("${app.cassandra.keyspace}")
    private String keyspace;

    @Value("${app.cassandra.consistency-level}")
    private String consistencyLevel;

    @Bean
    public CqlSession cqlSession() {
        List<InetSocketAddress> addresses = Arrays.stream(contactPoints.split(","))
                .map(String::trim)
                .map(hp -> {
                    String[] parts = hp.split(":");
                    String host = parts[0];
                    int port = parts.length > 1 ? Integer.parseInt(parts[1]) : 9042;
                    return new InetSocketAddress(host, port);
                })
                .toList();

        DriverConfigLoader loader = DriverConfigLoader.programmaticBuilder()
                .withString(DefaultDriverOption.REQUEST_CONSISTENCY, consistencyLevel)
                .withDuration(DefaultDriverOption.REQUEST_TIMEOUT, Duration.ofSeconds(5))
                .build();

        return CqlSession.builder()
                .addContactPoints(addresses)
                .withLocalDatacenter(localDatacenter)
                .withKeyspace(keyspace)
                .withConfigLoader(loader)
                .build();
    }

    @Bean
    public HealthIndicator cassandraHealthIndicator(CqlSession session) {
        return () -> {
            try {
                session.execute("SELECT release_version FROM system.local");
                long upNodes = session.getMetadata().getNodes().values().stream()
                        .filter(node -> node.getState().name().equals("UP"))
                        .count();
                return Health.up()
                        .withDetail("keyspace", keyspace)
                        .withDetail("upNodes", upNodes)
                        .build();
            } catch (Exception e) {
                return Health.down(e).build();
            }
        };
    }
}
