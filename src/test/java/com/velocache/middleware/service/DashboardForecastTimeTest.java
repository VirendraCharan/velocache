package com.velocache.middleware.service;

import com.velocache.middleware.dto.TrafficPointDto;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.api.parallel.Resources;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import tools.jackson.databind.ObjectMapper;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.TimeZone;

import static com.velocache.middleware.ForecastFixtures.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.util.ReflectionTestUtils.setField;

@ResourceLock(Resources.TIME_ZONE)
class DashboardForecastTimeTest {
    private static final String TENANT = "synthetic";
    private static final String ENDPOINT = "/api/data";
    @TempDir Path directory;
    private final DashboardService dashboard = new DashboardService();
    private final TenantTrafficService traffic = mock(TenantTrafficService.class);

    @BeforeEach
    void setUp() {
        setField(dashboard, "tenantTrafficService", traffic);
        setField(dashboard, "forecastContract", new ForecastContract(new ObjectMapper()));
        setField(dashboard, "forecastDirectory", directory.toFile());
        evaluateAt(WORKER_GENERATION);
    }

    @ParameterizedTest
    @CsvSource({
            "UTC, 23:58, 23:59, 00:00, 00:01, 00:02, 00:03",
            "Asia/Kolkata, 05:28, 05:29, 05:30, 05:31, 05:32, 05:33"
    })
    void formatsObservedAndForecastMinutesInSameDisplayZone(String zone,
            String first, String second, String third, String fourth, String fifth, String predicted) throws Exception {
        publish(YEAR_END_WORKER_OUTPUT);
        when(traffic.getCountsByEpochMinute(TENANT, ENDPOINT)).thenReturn(
                Map.of(29979358L, 1, 29979359L, 10, 29979360L, 1, 29979361L, 10, 29979362L, 1));
        TimeZone previous = TimeZone.getDefault();
        try {
            TimeZone.setDefault(TimeZone.getTimeZone(zone));
            var overlay = dashboard.getOverlay(TENANT, ENDPOINT, 5);
            assertEquals(15, overlay.getSeries().size());
            var history = overlay.getSeries().subList(0, 5);
            assertEquals(List.of(first, second, third, fourth, fifth),
                    history.stream().map(TrafficPointDto::getMinute).toList());
            assertEquals(List.of(1, 10, 1, 10, 1), history.stream().map(TrafficPointDto::getActual).toList());
            assertEquals(predicted, overlay.getSeries().get(5).getMinute());
            assertTrue(overlay.getSeries().subList(5, 15).stream().allMatch(point -> point.getActual() == null));
            assertEquals("ok", overlay.getForecast().getStatus());
            assertEquals("high", overlay.getForecast().getConfidence());
            assertEquals(predicted, overlay.getForecast().getPredictedMinute());
            assertEquals(4.6, overlay.getForecast().getBaseline());
        } finally {
            TimeZone.setDefault(previous);
        }
    }

    @Test
    void mapsExpiredAndStaleForecastsWithoutFutureMarker() throws Exception {
        publish(YEAR_END_WORKER_OUTPUT);
        evaluateAt(Instant.parse("2027-01-01T00:03:00Z"));
        assertStatusWithoutMarker("ok");
        evaluateAt(Instant.parse("2027-01-01T00:17:00.001Z"));
        assertStatusWithoutMarker("stale");

        // A newly generated document still cannot refresh an old observation.
        publish(YEAR_END_WORKER_OUTPUT.replace("00:02:27.418Z", "00:17:00.001Z")
                .replace("00:03:00.000Z", "00:18:00.000Z"));
        assertStatusWithoutMarker("stale");
    }

    @Test
    void handlesMissingUnsupportedMalformedAndFutureFiles() throws Exception {
        assertStatusWithoutMarker("missing");
        publish(YEAR_END_WORKER_OUTPUT.replace("\"schema_version\": 3", "\"schema_version\": 2"));
        assertStatusWithoutMarker("missing");
        publish("{");
        assertStatusWithoutMarker("missing");
        publish(YEAR_END_WORKER_OUTPUT.replace("00:02:27.418Z", "00:02:27.419Z"));
        assertStatusWithoutMarker("missing");
        publish(YEAR_END_WORKER_OUTPUT.replace("00:02:00.000Z", "00:03:00.000Z"));
        assertStatusWithoutMarker("missing");
    }

    @Test
    void acceptsFreshInsufficientHistoryAndIgnoresLegacyFiles() throws Exception {
        Path legacy = Files.createDirectory(directory.resolve("v2")).resolve(WORKER_FILENAME);
        String v2 = "{\"tenant_id\":\"synthetic\",\"generated_at\":\"2027-01-01T00:02:27\"}";
        Files.writeString(legacy, v2);
        assertStatusWithoutMarker("missing");
        publish(v2);
        assertStatusWithoutMarker("missing");
        publish(YEAR_END_WORKER_OUTPUT.replace("\"2027-01-01T00:03:00.000Z\"", "null")
                .replace("\"high\"", "\"low\"").replace("\"rhythm\"", "\"none\"")
                .replace("\"reason\": null", "\"reason\": \"insufficient_history\"").replace("4.6", "null"));
        assertStatusWithoutMarker("ok");
        assertEquals("low", dashboard.getForecastStatus(TENANT, ENDPOINT).getConfidence());
        assertEquals(v2, Files.readString(legacy));
    }

    @Test
    void isolatesExactTenantAndEndpoint() throws Exception {
        publish(YEAR_END_WORKER_OUTPUT.replace("\"synthetic\"", "\"Synthetic\""));
        assertStatusWithoutMarker("missing");
        publish(YEAR_END_WORKER_OUTPUT.replace("\"/api/data\"", "\"/api/Data\""));
        assertStatusWithoutMarker("missing");
        publish(YEAR_END_WORKER_OUTPUT);
        assertEquals("missing", dashboard.getForecastStatus("Synthetic", ENDPOINT).getStatus());
        assertEquals("missing", dashboard.getForecastStatus(TENANT, "/api/Data").getStatus());
    }

    private void publish(String json) throws Exception {
        Files.writeString(directory.resolve(WORKER_FILENAME), json);
    }

    private void evaluateAt(Instant now) {
        setField(dashboard, "clock", Clock.fixed(now, ZoneOffset.UTC));
    }

    private void assertStatusWithoutMarker(String expected) {
        var status = dashboard.getForecastStatus(TENANT, ENDPOINT);
        assertEquals(expected, status.getStatus());
        assertNull(status.getPredictedMinute());
    }
}
