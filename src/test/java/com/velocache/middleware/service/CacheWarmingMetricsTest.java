package com.velocache.middleware.service;

import com.velocache.middleware.dto.BenchmarkMetricsSnapshot.*;
import com.velocache.middleware.scheduler.CacheWarmingScheduler;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import tools.jackson.databind.ObjectMapper;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;

import static com.velocache.middleware.ForecastFixtures.*;
import static com.velocache.middleware.service.OriginSource.PREDICTIVE;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.*;
import static org.springframework.test.util.ReflectionTestUtils.setField;

class CacheWarmingMetricsTest {
    private static final Instant NOW = MIDNIGHT.minusSeconds(60);
    private static final String ENDPOINT = "/api/data";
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
        setField(scheduler, "forecastContract", new ForecastContract(new ObjectMapper()));
        setClock(NOW);
        setField(scheduler, "cacheKeyBuilder", new CacheKeyBuilder());
        setField(scheduler, "warmingEventLog", events);
        setField(scheduler, "stringRedisTemplate", redis);
        setField(scheduler, "forecastDirectory", forecasts.toFile());
        scheduler.setWarmingEnabled(true);
        forecast("high");
    }

    private void forecast(String confidence) throws Exception {
        String json = rhythm("a", ENDPOINT, NOW, NOW, MIDNIGHT);
        if (confidence.equals("low")) {
            json = json.replace("\"high\"", "\"low\"").replace("\"rhythm\"", "\"trend\"");
        }
        write("a", ENDPOINT, json);
    }

    private void write(String tenant, String endpoint, String json) throws Exception {
        Files.writeString(forecasts.resolve(new ForecastFileIdentity(tenant, endpoint).forecastName()), json);
    }

    private void setClock(Instant now) {
        setField(scheduler, "clock", Clock.fixed(now, ZoneOffset.UTC));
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
        verify(values).set(eq("velocache:cache-v2:61:2f6170692f64617461"), eq("origin-data-for-a/api/data"), any(Duration.class));
        verify(events).record("a", "/api/data", "predicted");
        verifyNoMoreInteractions(values);
    }

    @ParameterizedTest
    @ValueSource(ints = {-1, 0, 1, 60, 61})
    void enforcesExclusiveNowAndInclusiveLead(int seconds) throws Exception {
        Instant evaluation = MIDNIGHT.minusSeconds(seconds);
        setClock(evaluation);
        write("a", ENDPOINT, rhythm("a", ENDPOINT, NOW.minusSeconds(60), NOW.minusSeconds(60), MIDNIGHT));
        scheduler.warmCache();
        int expected = seconds > 0 && seconds <= 60 ? 1 : 0;
        check(new Origin(expected, expected, 0, 0), new Warming(expected, expected, 0, 0));
    }

    @ParameterizedTest
    @ValueSource(ints = {-1, 0, 1})
    void enforcesObservationAgeAtMillisecondBoundary(int millis) throws Exception {
        Instant observed = MIDNIGHT;
        Instant evaluation = observed.plusSeconds(900).plusMillis(millis);
        Instant spike = observed.plusSeconds(millis < 0 ? 900 : 960);
        setClock(evaluation);
        write("a", ENDPOINT, rhythm("a", ENDPOINT, observed, evaluation, spike));
        scheduler.warmCache();
        int expected = millis <= 0 ? 1 : 0;
        check(new Origin(expected, expected, 0, 0), new Warming(expected, expected, 0, 0));
    }

    @Test
    void rejectsFutureGenerationAndObservationAfterGeneration() throws Exception {
        write("a", ENDPOINT, rhythm("a", ENDPOINT, NOW, NOW.plusMillis(1), MIDNIGHT));
        scheduler.warmCache();
        write("a", ENDPOINT, rhythm("a", ENDPOINT, NOW, NOW.minusMillis(1), MIDNIGHT));
        scheduler.warmCache();
        write("a", ENDPOINT, rhythm("a", ENDPOINT, MIDNIGHT, NOW, MIDNIGHT.plusSeconds(60)));
        scheduler.warmCache();
        check(new Origin(0, 0, 0, 0), new Warming(0, 0, 0, 0));
        verifyNoInteractions(values, events);
    }

    @Test
    void expiredDispatchReleasesClaimWithoutRecordingAnAttempt() {
        Clock clock = mock(Clock.class);
        when(clock.instant()).thenReturn(NOW, MIDNIGHT, NOW, NOW);
        setField(scheduler, "clock", clock);

        scheduler.warmCache();
        check(new Origin(0, 0, 0, 0), new Warming(0, 0, 0, 0));
        verifyNoInteractions(values, events);

        // Replay the initial instant to test claim release independently of age and cleanup.
        scheduler.warmCache();
        check(new Origin(1, 1, 0, 0), new Warming(1, 1, 0, 0));
        verify(clock, times(4)).instant();
    }

    @Test
    void workerOutputAndCaseDistinctTenantWarmIndependentlyUsingOneEligibilitySnapshot() throws Exception {
        Files.writeString(forecasts.resolve(WORKER_FILENAME), YEAR_END_WORKER_OUTPUT);
        write("Synthetic", ENDPOINT, YEAR_END_WORKER_OUTPUT.replace("\"synthetic\"", "\"Synthetic\""));
        Clock clock = mock(Clock.class);
        when(clock.instant()).thenReturn(WORKER_GENERATION, WORKER_GENERATION.plusSeconds(1));
        setField(scheduler, "clock", clock);

        scheduler.warmCache();

        verify(values).set(eq("velocache:cache-v2:73796e746865746963:2f6170692f64617461"), anyString(), any(Duration.class));
        verify(values).set(eq("velocache:cache-v2:53796e746865746963:2f6170692f64617461"), anyString(), any(Duration.class));
        verify(clock, times(3)).instant();
    }

    @Test
    void ignoresOtherEndpointsAndLegacyFilesWithoutDeletingThem() throws Exception {
        String legacy = "{\"tenant_id\":\"a\",\"endpoint\":\"/api/data\"}";
        write("a", ENDPOINT, legacy);
        write("a", "/api/track", rhythm("a", "/api/track", NOW, NOW, MIDNIGHT));
        var oldDirectory = Files.createDirectory(forecasts.resolve("v2"));
        var oldFile = Files.writeString(oldDirectory.resolve(new ForecastFileIdentity("a", ENDPOINT).forecastName()), legacy);
        scheduler.warmCache();
        check(new Origin(0, 0, 0, 0), new Warming(0, 0, 0, 0));
        verifyNoInteractions(values, events);
        assertEquals(legacy, Files.readString(oldFile));
        assertTrue(Files.exists(forecasts.resolve(new ForecastFileIdentity("a", ENDPOINT).forecastName())));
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
