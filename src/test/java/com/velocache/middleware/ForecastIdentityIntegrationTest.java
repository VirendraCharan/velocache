package com.velocache.middleware;

import com.velocache.middleware.scheduler.CacheWarmingScheduler;
import com.velocache.middleware.scheduler.TelemetryExportScheduler;
import com.velocache.middleware.service.*;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.nio.file.Files;
import java.time.Clock;
import java.time.ZoneOffset;
import java.util.HashSet;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static com.velocache.middleware.ForecastFixtures.*;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
class ForecastIdentityIntegrationTest extends TestcontainersIntegrationSupport {
    @TestConfiguration
    static class FixedTime {
        @Bean
        @Primary
        Clock integrationClock() {
            return Clock.fixed(MIDNIGHT.minusSeconds(60), ZoneOffset.UTC);
        }
    }

    @Autowired StringRedisTemplate redis;
    @Autowired TenantTrafficService traffic;
    @Autowired TelemetryExportScheduler exporter;
    @Autowired DashboardService dashboard;
    @Autowired CacheWarmingScheduler warmer;
    @Autowired CacheKeyBuilder cache;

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
        assertEquals(legacyJson, Files.readString(legacy));
        redis.delete(cache.build(tenant, endpoint));
    }
}
