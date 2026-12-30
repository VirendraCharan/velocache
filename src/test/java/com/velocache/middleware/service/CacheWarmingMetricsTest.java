package com.velocache.middleware.service;

import com.velocache.middleware.dto.BenchmarkMetricsSnapshot.*;
import com.velocache.middleware.scheduler.CacheWarmingScheduler;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import tools.jackson.databind.ObjectMapper;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.LocalDateTime;

import static com.velocache.middleware.service.OriginSource.PREDICTIVE;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.*;
import static org.springframework.test.util.ReflectionTestUtils.setField;

class CacheWarmingMetricsTest {
    @TempDir Path forecasts;
    private final BenchmarkMetrics metrics = new BenchmarkMetrics(true, "a");
    private final CacheWarmingScheduler scheduler = new CacheWarmingScheduler();
    private final WarmingEventLog events = mock(WarmingEventLog.class);
    private final OriginService origin = spy(new OriginService(metrics));
    @SuppressWarnings("unchecked")
    private final ValueOperations<String, String> values = mock(ValueOperations.class);

    @BeforeEach
    void setUp() throws Exception {
        var redis = mock(StringRedisTemplate.class);
        when(redis.opsForValue()).thenReturn(values);
        setField(scheduler, "metrics", metrics);
        setField(scheduler, "originService", origin);
        setField(scheduler, "objectMapper", new ObjectMapper());
        setField(scheduler, "cacheKeyBuilder", new CacheKeyBuilder());
        setField(scheduler, "warmingEventLog", events);
        setField(scheduler, "stringRedisTemplate", redis);
        setField(scheduler, "forecastDirectory", forecasts.toFile());
        scheduler.setWarmingEnabled(true);
        forecast("high");
    }

    private void forecast(String confidence) throws Exception {
        var now = LocalDateTime.now();
        var file = new ForecastFileIdentity("a", "/api/data").forecastName();
        Files.writeString(forecasts.resolve(file), """
                {"tenant_id":"a","endpoint":"/api/data","confidence":"%s",
                 "generated_at":"%s","predicted_spike_at":"%s"}
                """.formatted(confidence, now, now.plusSeconds(55)));
    }

    private void check(Origin expected, Warming writes) {
        var snapshot = metrics.snapshot("a", true, new Cache(0, 0));
        assertEquals(expected, snapshot.origin().get(PREDICTIVE));
        assertEquals(writes, snapshot.warming());
    }

    @Test
    void duplicateForecastWritesAndRecordsOnlyOnce() {
        scheduler.warmCache();
        scheduler.warmCache();
        check(new Origin(1, 1, 0, 0), new Warming(1, 1, 0, 0));
        verify(values).set(eq("velocache:cache:a:/api/data"), eq("origin-data-for-a/api/data"), any(Duration.class));
        verify(events).record("a", "/api/data", "predicted");
        verifyNoMoreInteractions(values);
    }

    @Test
    void lowConfidenceNeverStartsWarming() throws Exception {
        forecast("low");
        scheduler.warmCache();
        check(new Origin(0, 0, 0, 0), new Warming(0, 0, 0, 0));
        verifyNoInteractions(values, events);
    }

    @Test
    void predictiveOriginFailureAllowsRetry() {
        doThrow(new IllegalStateException()).doCallRealMethod().when(origin).simulateFetch("a", "/api/data");
        scheduler.warmCache();
        check(new Origin(1, 0, 1, 0), new Warming(1, 0, 1, 0));
        verifyNoInteractions(values, events);
        scheduler.warmCache();
        check(new Origin(2, 1, 1, 0), new Warming(2, 1, 1, 0));
    }

    @Test
    void failedWritePreservesOriginSuccess() {
        doThrow(new IllegalStateException()).when(values).set(anyString(), anyString(), any(Duration.class));
        scheduler.warmCache();
        check(new Origin(1, 1, 0, 0), new Warming(1, 0, 1, 0));
        verifyNoInteractions(events);
    }

    @Test
    void eventFailureAfterAcknowledgementDoesNotCountAsWriteFailure() {
        doThrow(new IllegalStateException()).when(events).record("a", "/api/data", "predicted");
        scheduler.warmCache();
        verify(events).record("a", "/api/data", "predicted");
        check(new Origin(1, 1, 0, 0), new Warming(1, 1, 0, 0));
    }
}
