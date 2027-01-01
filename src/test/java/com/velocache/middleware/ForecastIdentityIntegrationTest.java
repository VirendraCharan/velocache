package com.velocache.middleware;

import com.velocache.middleware.scheduler.CacheWarmingScheduler;
import com.velocache.middleware.scheduler.TelemetryExportScheduler;
import com.velocache.middleware.dto.TrafficPointDto;
import com.velocache.middleware.service.*;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.data.redis.RedisSystemException;
import org.springframework.test.util.ReflectionTestUtils;

import java.nio.file.Files;
import java.time.Clock;
import java.time.Duration;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.*;
import static com.velocache.middleware.ForecastFixtures.*;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
class ForecastIdentityIntegrationTest extends TestcontainersIntegrationSupport {
    @TestConfiguration
    static class FixedTime {
        @Bean
        @Primary
        Clock integrationClock() {
            return Clock.fixed(MIDNIGHT.minusSeconds(50), ZoneOffset.UTC);
        }
    }

    @Autowired StringRedisTemplate redis;
    @Autowired RedisTemplate<String, Object> redisTemplate;
    @Autowired TenantTrafficService traffic;
    @Autowired TelemetryExportScheduler exporter;
    @Autowired TelemetryExportService telemetryExport;
    @Autowired DashboardService dashboard;
    @Autowired CacheWarmingScheduler warmer;
    @Autowired CacheKeyBuilder cache;
    @Autowired CacheAsideService cacheAside;
    @Autowired Clock clock;

    @Test
    void excludesExpiredScoresFromAnIdleKeyWithoutChangingIt() {
        String tenant = "retention-idle";
        String endpoint = "/api/data";
        String key = TelemetryKey.encode(tenant, endpoint);
        // Offset the cutoff into the minute to exercise the oldest partial bucket.
        long cutoff = clock.millis() - 900_000;
        redis.opsForZSet().add(key, "before", cutoff - 1);
        redis.opsForZSet().add(key, "at", cutoff);
        redis.opsForZSet().add(key, "after", cutoff + 1);
        try {
            assertEquals(-1L, redis.getExpire(key, TimeUnit.MILLISECONDS));
            assertEquals(Map.of(Math.floorDiv(cutoff + 1, 60_000), 1),
                    traffic.getCountsByEpochMinute(tenant, endpoint));
            assertEquals(3L, redis.opsForZSet().zCard(key));
            assertEquals(-1L, redis.getExpire(key, TimeUnit.MILLISECONDS));
            redis.opsForZSet().add(key, "midnight", MIDNIGHT.toEpochMilli());
            assertEquals(List.of(Math.floorDiv(cutoff + 1, 60_000), Math.floorDiv(MIDNIGHT.toEpochMilli(), 60_000)),
                    List.copyOf(traffic.getCountsByEpochMinute(tenant, endpoint).keySet()));
        } finally {
            redis.delete(key);
        }
    }

    @Test
    void newTrafficKeyReceivesAnIdleTtl() {
        String tenant = "retention-new";
        String endpoint = "/api/data";
        String key = TelemetryKey.encode(tenant, endpoint);
        try {
            traffic.recordRequest(tenant, endpoint);
            assertEquals(1L, redis.opsForZSet().zCard(key));
            long ttl = redis.getExpire(key, TimeUnit.MILLISECONDS);
            assertTrue(ttl > 0 && ttl <= 900_000, "Expected a positive idle TTL, got " + ttl);
            assertTrue(redis.expire(key, Duration.ofMinutes(2)));
            traffic.recordRequest(tenant, endpoint);
            assertEquals(2L, redis.opsForZSet().zCard(key));
            long refreshedTtl = redis.getExpire(key, TimeUnit.MILLISECONDS);
            assertTrue(refreshedTtl > 120_000 && refreshedTtl <= 900_000,
                    "Expected a refreshed idle TTL, got " + refreshedTtl);
        } finally {
            redis.delete(key);
        }
    }

    @Test
    void concurrentSameMillisecondWritesPruneAndKeepIdentitiesSeparate() throws Exception {
        String tenant = "retention:Concurrent";
        String endpoint = "/api/Data";
        String otherTenant = "retention:concurrent";
        String otherEndpoint = "/api/data";
        String key = TelemetryKey.encode(tenant, endpoint);
        List<String> keys = List.of(key, TelemetryKey.encode(otherTenant, endpoint),
                TelemetryKey.encode(tenant, otherEndpoint));
        long now = clock.millis();
        redis.opsForZSet().add(key, "before", now - 900_001);
        redis.opsForZSet().add(key, "at", now - 900_000);
        redis.opsForZSet().add(key, "after", now - 899_999);
        int writers = 16;
        var barrier = new CyclicBarrier(writers);
        var pool = Executors.newFixedThreadPool(writers);
        try {
            List<Future<?>> writes = new ArrayList<>();
            for (int i = 0; i < writers; i++) {
                writes.add(pool.submit(() -> {
                    barrier.await(10, TimeUnit.SECONDS);
                    traffic.recordRequest(tenant, endpoint);
                    return null;
                }));
            }
            for (var write : writes) {
                write.get(10, TimeUnit.SECONDS);
            }
            traffic.recordRequest(otherTenant, endpoint);
            traffic.recordRequest(tenant, otherEndpoint);

            assertEquals(Set.of("after"), redis.opsForZSet().rangeByScore(key, Double.NEGATIVE_INFINITY, now - 1));
            assertEquals(writers, redis.opsForZSet().rangeByScore(key, now, now).size());
            assertEquals(writers + 1L, redis.opsForZSet().zCard(key));
            long ttl = redis.getExpire(key, TimeUnit.MILLISECONDS);
            assertTrue(ttl > 0 && ttl <= 900_000, "Expected the reactivated key to expire, got " + ttl);
            assertEquals(Map.of(Math.floorDiv(now, 60_000), 1), traffic.getCountsByEpochMinute(otherTenant, endpoint));
            assertEquals(Map.of(Math.floorDiv(now, 60_000), 1), traffic.getCountsByEpochMinute(tenant, otherEndpoint));
        } finally {
            pool.shutdownNow();
            redis.delete(keys);
        }
    }

    @Test
    void exportsHeaderOnlyBeforeAndAfterAnIdleKeyExpires() throws Exception {
        var identity = new ForecastFileIdentity("retention-expiring", "/api/data");
        String key = TelemetryKey.encode(identity.tenant(), identity.endpoint());
        var path = forecastDirectory.resolve(identity.digest() + "-export.csv");
        String header = "v3,\"retention-expiring\",\"/api/data\"\nepoch_minute,request_count\n";
        long oldScore = clock.millis() - 900_001;
        redis.opsForZSet().add(key, "old", oldScore);
        try {
            assertTrue(traffic.getAllTrafficKeys().contains(key));
            telemetryExport.exportToCsv(TelemetryKey.parse(key));
            assertEquals(header, Files.readString(path));
            assertTrue(redis.hasKey(key));

            // The production script sets the short TTL on the already-discovered key.
            assertEquals(1L, redisTemplate.execute(recordTrafficScript(), List.of(key),
                    Long.toString(oldScore), Long.toString(oldScore - 900_000), "500", "short-lived"));
            await().atMost(Duration.ofSeconds(5)).until(() -> Boolean.FALSE.equals(redis.hasKey(key)));

            Files.writeString(path, header + "29979343,1\n");
            telemetryExport.exportToCsv(TelemetryKey.parse(key));
            assertEquals(header, Files.readString(path));
            assertEquals(List.of(0, 0, 0), dashboard.getTrafficSeries(identity.tenant(), identity.endpoint(), 3)
                    .stream().map(TrafficPointDto::getActual).toList());
        } finally {
            redis.delete(key);
            Files.deleteIfExists(path);
        }
    }

    @Test
    void scriptRejectsInvalidExpirationBeforeMutating() {
        String key = TelemetryKey.encode("retention-invalid-arguments", "/api/data");
        long now = clock.millis();
        redis.opsForZSet().add(key, "old", now - 900_000);
        try {
            var error = assertThrows(RedisSystemException.class, () -> redisTemplate.execute(recordTrafficScript(),
                    List.of(key), Long.toString(now), Long.toString(now - 900_000), "0", "new"));
            assertTrue(error.getMostSpecificCause().getMessage().contains("Invalid traffic recording arguments"));
            assertEquals(Set.of("old"), redis.opsForZSet().range(key, 0, -1));
            assertEquals(-1L, redis.getExpire(key, TimeUnit.MILLISECONDS));
        } finally {
            redis.delete(key);
        }
    }

    @SuppressWarnings("unchecked")
    private RedisScript<Long> recordTrafficScript() {
        return (RedisScript<Long>) ReflectionTestUtils.getField(TenantTrafficService.class, "RECORD_TRAFFIC_SCRIPT");
    }

    @Test
    void canonicalIdentities() {
        assertEquals("82eab67f94ee7ad7c158ca7e7162b932e8e6f8ef6c37148f3d8883a0bd26521a", new ForecastFileIdentity("A", "/api/data").digest());
        assertEquals("5d46dfb65b3577ed117af3151a734eed60247ba44b0209e1f8edcad8952886f2", new ForecastFileIdentity("é:__", "/~雪").digest());
        var hashes = new HashSet<String>();
        for (String tenant : List.of("A", "a", "a:__", " ../雪", "é", "e\u0301", "長".repeat(255))) {
            for (String endpoint : List.of("/A", "/a", "~a", "../:__", "x".repeat(512))) {
                var identity = new ForecastFileIdentity(tenant, endpoint);
                assertEquals(identity, TelemetryKey.parse(TelemetryKey.encode(tenant, endpoint)));
                assertTrue(hashes.add(identity.digest()));
                assertTrue(identity.forecastName().matches("[0-9a-f]{64}-forecast[.]json"));
            }
        }
        for (String tail : List.of("61:2F", "6:61", "ff:61", "61:", "61:61:61", "zz:61")) {
            assertThrows(IllegalArgumentException.class, () -> TelemetryKey.parse("velocache:traffic-v2:" + tail));
        }
    }

    @Test
    void exportsV3TelemetryOnlyFromValidV2Keys() throws Exception {
        String legacy = "velocache:traffic:old:/api/data";
        String malformed = "velocache:traffic-v2:ff:61";
        redis.opsForValue().set(legacy, "legacy");
        redis.opsForValue().set(malformed, "invalid");
        var identity = new ForecastFileIdentity("a:__,\"雪", "/A~");
        traffic.recordRequest(identity.tenant(), identity.endpoint());
        assertFalse(traffic.getAllTrafficKeys().contains(legacy));
        exporter.checkIn();
        String csv = Files.readString(forecastDirectory.resolve(identity.digest() + "-export.csv"));
        assertTrue(csv.startsWith("v3,\"a:__,\"\"雪\",\"/A~\"\nepoch_minute,request_count\n"));
        assertEquals("legacy", redis.opsForValue().get(legacy));
        redis.delete(List.of(legacy, malformed, TelemetryKey.encode(identity.tenant(), identity.endpoint())));
    }

    @Test
    void dashboardAndWarmerRequireMatchingIdentity() throws Exception {
        String endpoint = "/api/data";
        String tenant = "Case:__";
        String other = "case:__";
        var now = MIDNIGHT.minusSeconds(60);
        String json = rhythm(tenant, endpoint, now, now, MIDNIGHT);
        String legacyJson = """
                {"tenant_id":"Case:__","endpoint":"/api/data","confidence":"high",
                 "generated_at":"2026-12-31T23:59:00","predicted_spike_at":"2027-01-01T00:00:00"}
                """;
        var legacy = forecastDirectory.resolve("Case__~api~data-forecast.json");
        Files.writeString(legacy, legacyJson);
        Files.writeString(forecastDirectory.resolve(new ForecastFileIdentity(other, endpoint).forecastName()), json);
        Files.writeString(forecastDirectory.resolve(new ForecastFileIdentity(tenant, "/api/Data").forecastName()), json);
        Files.writeString(forecastDirectory.resolve("0".repeat(64) + "-forecast.json"), "{");
        assertEquals("missing", dashboard.getForecastStatus(other, endpoint).getStatus());
        warmer.warmCache();
        assertFalse(redis.hasKey(cache.build(tenant, endpoint)));
        Files.writeString(forecastDirectory.resolve(new ForecastFileIdentity(tenant, endpoint).forecastName()), json);
        assertEquals("ok", dashboard.getForecastStatus(tenant, endpoint).getStatus());
        assertEquals("missing", dashboard.getForecastStatus(tenant, "/api/Data").getStatus());
        warmer.warmCache();
        assertTrue(redis.hasKey(cache.build(tenant, endpoint)));
        assertFalse(redis.hasKey(cache.build(other, endpoint)));
        String warmedValue = redis.opsForValue().get(cache.build(tenant, endpoint));
        assertEquals("origin-data-for-" + tenant + endpoint, warmedValue);
        long hits = dashboard.getCacheStats(tenant).getHits();
        assertEquals(warmedValue, cacheAside.getOrLoad(tenant, endpoint));
        assertEquals(hits + 1, dashboard.getCacheStats(tenant).getHits());
        assertEquals(legacyJson, Files.readString(legacy));
        redis.delete(cache.build(tenant, endpoint));
    }
}
