package com.feedrank.feedapi;

import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Bean;
import org.testcontainers.containers.GenericContainer;

/** Real Redis for integration tests; same image as docker-compose.yml. */
@TestConfiguration(proxyBeanMethods = false)
public class RedisContainerConfiguration {

    public static final String IMAGE = "redis:7.4.10-alpine";

    @Bean
    @ServiceConnection(name = "redis")
    GenericContainer<?> redis() {
        return new GenericContainer<>(IMAGE).withExposedPorts(6379);
    }
}
