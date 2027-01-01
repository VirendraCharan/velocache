package com.velocache.middleware;

import com.velocache.middleware.entity.TrafficLog;
import com.velocache.middleware.repository.TrafficLogRepository;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.MigrationState;
import org.flywaydb.core.api.output.MigrateResult;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.annotation.Transactional;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

@Testcontainers
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
@Transactional
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class FlywayMigrationIntegrationTest {

    @Container
    private static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>(
            DockerImageName.parse("postgres:17"))
            .withDatabaseName("velocache_flyway_test")
            .withUsername("velocache_flyway_test")
            .withPassword("velocache_flyway_test");

    @Container
    private static final GenericContainer<?> REDIS = new GenericContainer<>(
            DockerImageName.parse("redis:7-alpine"))
            .withExposedPorts(6379);

    @org.junit.jupiter.api.io.TempDir
    static java.nio.file.Path forecastDirectory;

    @DynamicPropertySource
    static void registerContainerProperties(DynamicPropertyRegistry registry) {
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
        registry.add("spring.jpa.hibernate.ddl-auto", () -> "validate");
        registry.add("spring.data.redis.host", REDIS::getHost);
        registry.add("spring.data.redis.port", () -> REDIS.getMappedPort(6379));
    }

    @Autowired
    private Flyway flyway;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private TrafficLogRepository trafficLogRepository;

    @PersistenceContext
    private EntityManager entityManager;

    @Test
    void freshDatabaseAppliesV1AndV2ExactlyOnce() {
        flyway.validate();

        var migrationInfo = flyway.info();
        var availableMigrations = migrationInfo.all();
        assertTrue(availableMigrations.length > 0);
        assertEquals(0, migrationInfo.pending().length);
        for (var migration : availableMigrations) {
            assertEquals(MigrationState.SUCCESS, migration.getState(), migration.getScript());
        }

        assertMigrationAppliedExactlyOnce("1");
        assertMigrationAppliedExactlyOnce("2");
        assertEquals(0, jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM flyway_schema_history WHERE success = FALSE", Integer.class));
        assertCompositeIndex();
    }

    @Test
    void v1CreatesTheExpectedTrafficLogSchema() {
        assertColumn("id", "bigint", null, "NO", null, "YES", "BY DEFAULT");
        assertColumn("endpoint", "character varying", 255, "YES", null, "NO", null);
        assertColumn("recorded_at", "timestamp without time zone", null, "YES", 6, "NO", null);
        assertColumn("request_count", "integer", null, "NO", null, "NO", null);
        assertColumn("tenant_id", "character varying", 255, "YES", null, "NO", null);

        List<String> primaryKeyColumns = jdbcTemplate.queryForList(
                "SELECT kcu.column_name " +
                        "FROM information_schema.table_constraints tc " +
                        "JOIN information_schema.key_column_usage kcu " +
                        "ON tc.constraint_name = kcu.constraint_name " +
                        "AND tc.table_schema = kcu.table_schema " +
                        "WHERE tc.table_schema = current_schema() " +
                        "AND tc.table_name = 'traffic_log' " +
                        "AND tc.constraint_type = 'PRIMARY KEY'",
                String.class);
        assertEquals(List.of("id"), primaryKeyColumns);
    }

    @Test
    void identityGeneratedRecordsPersistAndReloadWithTheirFields() {
        TrafficLog first = trafficLog(
                "persist-first", "tenant-persist-first", 13,
                LocalDateTime.of(2025, 4, 5, 6, 7, 8, 123456000));
        TrafficLog second = trafficLog(
                "persist-second", "tenant-persist-second", 27,
                LocalDateTime.of(2025, 4, 5, 6, 8, 9, 654321000));

        trafficLogRepository.saveAndFlush(first);
        trafficLogRepository.saveAndFlush(second);

        assertNotNull(first.getId());
        assertNotNull(second.getId());
        assertNotEquals(first.getId(), second.getId());

        Long firstId = first.getId();
        Long secondId = second.getId();
        entityManager.clear();

        TrafficLog reloadedFirst = trafficLogRepository.findById(firstId).orElseThrow();
        TrafficLog reloadedSecond = trafficLogRepository.findById(secondId).orElseThrow();
        assertTrafficLog(reloadedFirst, "persist-first", "tenant-persist-first", 13,
                LocalDateTime.of(2025, 4, 5, 6, 7, 8, 123456000));
        assertTrafficLog(reloadedSecond, "persist-second", "tenant-persist-second", 27,
                LocalDateTime.of(2025, 4, 5, 6, 8, 9, 654321000));
    }

    @Test
    void timestampPersistsAtMicrosecondPrecisionWithoutTimezoneSemantics() {
        LocalDateTime recordedAt = LocalDateTime.of(2025, 6, 7, 8, 9, 10, 123456000);
        TrafficLog log = trafficLog("timestamp-precision", "tenant-timestamp", 41, recordedAt);
        trafficLogRepository.saveAndFlush(log);

        Long id = log.getId();
        entityManager.clear();

        TrafficLog reloaded = trafficLogRepository.findById(id).orElseThrow();
        assertEquals(recordedAt, reloaded.getRecordedAt());
        assertEquals(123456000, reloaded.getRecordedAt().getNano());
    }

    @Test
    void repeatedMigrationDoesNotReexecuteV1OrLosePersistedData() {
        TrafficLog log = trafficLog("repeat-migration", "tenant-repeat", 59,
                LocalDateTime.of(2025, 8, 9, 10, 11, 12, 987654000));
        trafficLogRepository.saveAndFlush(log);
        Long id = log.getId();
        assertMigrationAppliedExactlyOnce("1");
        assertMigrationAppliedExactlyOnce("2");
        assertCompositeIndex();

        MigrateResult migration = flyway.migrate();

        assertTrue(migration.success);
        assertEquals(0, migration.migrationsExecuted);
        assertMigrationsAppliedSuccessfully();
        assertCompositeIndex();
        entityManager.clear();
        assertTrafficLog(trafficLogRepository.findById(id).orElseThrow(), "repeat-migration", "tenant-repeat", 59,
                LocalDateTime.of(2025, 8, 9, 10, 11, 12, 987654000));
    }

    private void assertColumn(
            String columnName,
            String dataType,
            Integer characterMaximumLength,
            String nullable,
            Integer datetimePrecision,
            String identity,
            String identityGeneration) {
        Map<String, Object> column = jdbcTemplate.queryForMap(
                "SELECT data_type, character_maximum_length, is_nullable, datetime_precision, " +
                        "is_identity, identity_generation " +
                        "FROM information_schema.columns " +
                        "WHERE table_schema = current_schema() " +
                        "AND table_name = 'traffic_log' AND column_name = ?",
                columnName);
        assertEquals(dataType, column.get("data_type"), columnName + " type");
        assertEquals(nullable, column.get("is_nullable"), columnName + " nullability");
        assertEquals(identity, column.get("is_identity"), columnName + " identity flag");
        assertEquals(identityGeneration, column.get("identity_generation"), columnName + " identity mode");
        assertNullableNumber(characterMaximumLength, column.get("character_maximum_length"),
                columnName + " character length");
        assertNullableNumber(datetimePrecision, column.get("datetime_precision"),
                columnName + " timestamp precision");
    }

    private void assertNullableNumber(Integer expected, Object actual, String description) {
        if (expected == null) {
            assertNull(actual, description);
        } else {
            assertTrue(actual instanceof Number, description);
            assertEquals(expected.intValue(), ((Number) actual).intValue(), description);
        }
    }

    private void assertMigrationsAppliedSuccessfully() {
        flyway.validate();
        var migrationInfo = flyway.info();
        for (var migration : migrationInfo.all()) {
            assertEquals(MigrationState.SUCCESS, migration.getState(), migration.getScript());
        }
        assertEquals(0, migrationInfo.pending().length);
        assertEquals(0, jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM flyway_schema_history WHERE success = FALSE", Integer.class));
        assertMigrationAppliedExactlyOnce("1");
        assertMigrationAppliedExactlyOnce("2");
    }

    private void assertMigrationAppliedExactlyOnce(String version) {
        long appliedCount = java.util.Arrays.stream(flyway.info().applied())
                .filter(migration -> migration.getVersion() != null
                        && version.equals(migration.getVersion().getVersion())
                        && migration.getState() == MigrationState.SUCCESS)
                .count();
        assertEquals(1L, appliedCount, "Successful applied migration V" + version);
        assertEquals(1, jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM flyway_schema_history WHERE version = ?", Integer.class, version),
                "History entries for V" + version);
        assertEquals(1, jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM flyway_schema_history WHERE version = ? AND success = TRUE",
                Integer.class, version), "Successful history entries for V" + version);
    }

    private void assertCompositeIndex() {
        Map<String, Object> index = jdbcTemplate.queryForMap(
                "SELECT access_method, is_unique, is_valid, is_ready, indexed_columns " +
                        "FROM (" +
                        "SELECT am.amname AS access_method, i.indisunique AS is_unique, " +
                        "i.indisvalid AS is_valid, i.indisready AS is_ready, " +
                        "(SELECT string_agg(attribute.attname, ',' ORDER BY key_column.ordinality) " +
                        "FROM unnest(i.indkey) WITH ORDINALITY AS key_column(attnum, ordinality) " +
                        "JOIN pg_attribute attribute ON attribute.attrelid = table_class.oid " +
                        "AND attribute.attnum = key_column.attnum " +
                        "WHERE key_column.ordinality <= i.indnkeyatts) AS indexed_columns " +
                        "FROM pg_class table_class " +
                        "JOIN pg_namespace table_namespace ON table_namespace.oid = table_class.relnamespace " +
                        "JOIN pg_index i ON i.indrelid = table_class.oid " +
                        "JOIN pg_class index_class ON index_class.oid = i.indexrelid " +
                        "JOIN pg_am am ON am.oid = index_class.relam " +
                        "WHERE table_namespace.nspname = current_schema() " +
                        "AND table_class.relname = 'traffic_log' " +
                        "AND index_class.relname = ?" +
                        ") index_metadata",
                "idx_traffic_log_tenant_endpoint");
        assertEquals("btree", index.get("access_method"));
        assertEquals(false, index.get("is_unique"));
        assertEquals(true, index.get("is_valid"));
        assertEquals(true, index.get("is_ready"));
        assertEquals("tenant_id,endpoint", index.get("indexed_columns"));
    }

    private TrafficLog trafficLog(String endpoint, String tenantId, int requestCount, LocalDateTime recordedAt) {
        TrafficLog log = new TrafficLog();
        log.setEndpoint(endpoint);
        log.setTenantId(tenantId);
        log.setRequestCount(requestCount);
        log.setRecordedAt(recordedAt);
        return log;
    }

    private void assertTrafficLog(
            TrafficLog log, String endpoint, String tenantId, int requestCount, LocalDateTime recordedAt) {
        assertEquals(endpoint, log.getEndpoint());
        assertEquals(tenantId, log.getTenantId());
        assertEquals(requestCount, log.getRequestCount());
        assertEquals(recordedAt, log.getRecordedAt());
    }
}
