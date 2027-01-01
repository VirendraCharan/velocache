package com.velocache.middleware;

import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

/**
 * Shared disposable infrastructure for Spring integration tests.
 *
 * Containers live for the test JVM so Spring's cached application contexts
 * never retain connection details for containers stopped between test classes.
 */
abstract class TestcontainersIntegrationSupport {

    private static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>(
            DockerImageName.parse("postgres:17"))
            .withDatabaseName("velocache_test")
            .withUsername("velocache_test")
            .withPassword("velocache_test");

    private static final GenericContainer<?> REDIS = new GenericContainer<>(
            DockerImageName.parse("redis:7-alpine"))
            .withExposedPorts(6379);

    static {
        POSTGRES.start();
        try {
            REDIS.start();
        } catch (RuntimeException exception) {
            POSTGRES.stop();
            throw exception;
        }

        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            try {
                REDIS.stop();
            } finally {
                POSTGRES.stop();
            }
        }, "velocache-testcontainers-shutdown"));
    }

    @org.junit.jupiter.api.io.TempDir
    static java.nio.file.Path forecastDirectory;

    @DynamicPropertySource
    static void registerContainerProperties(DynamicPropertyRegistry registry) {
        if (!POSTGRES.isRunning() || !REDIS.isRunning()) {
            throw new IllegalStateException("Disposable PostgreSQL and Redis test containers must be running");
        }

        registry.add("velocache.forecast-directory", () -> forecastDirectory.toString());
        registry.add("velocache.jwt-secret", () -> JwtRejectionRegressionTest.SECRET);
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
        registry.add("spring.flyway.url", POSTGRES::getJdbcUrl);
        registry.add("spring.flyway.user", POSTGRES::getUsername);
        registry.add("spring.flyway.password", POSTGRES::getPassword);
        registry.add("spring.flyway.enabled", () -> true);
        registry.add("spring.flyway.locations", () -> "classpath:db/migration");
        registry.add("spring.data.redis.host", REDIS::getHost);
        registry.add("spring.data.redis.port", () -> REDIS.getMappedPort(6379));
        registry.add("spring.jpa.hibernate.ddl-auto", () -> "validate");
    }
}
