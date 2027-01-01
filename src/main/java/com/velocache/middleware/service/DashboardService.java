package com.velocache.middleware.service;

import com.velocache.middleware.dto.*;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.RedisSystemException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.File;
import java.time.Instant;
import java.time.Clock;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

@Service
public class DashboardService {
    @Autowired
    private MeterRegistry meterRegistry;
    @Autowired
    private TenantTrafficService tenantTrafficService;
    @Autowired
    private ObjectMapper objectMapper;
    @Autowired
    private ForecastContract forecastContract;
    @Autowired
    private Clock clock;

    @org.springframework.beans.factory.annotation.Value("${velocache.forecast-directory:forecaster/v3}")
    private File forecastDirectory;
    private static final DateTimeFormatter MINUTE_LABEL = DateTimeFormatter.ofPattern("HH:mm");

    private long readCounter(String name, String tenant) {
        Counter counter = meterRegistry.find(name).tag("tenant", tenant).counter();
        return counter == null ? 0 : (long) counter.count();
    }

    public CacheStatsDto getCacheStats(String tenantId) {
        long hits = readCounter("cache_hit_total", tenantId);
        long misses = readCounter("cache_miss_total", tenantId);
        long total = hits + misses;
        double hitRate = total == 0 ? 0 : (double) hits / total;
        return new CacheStatsDto(tenantId, hits, misses, hitRate);
    }

    public JsonNode getBenchmark() {
        File file = new File("simulator/results/benchmark-latest.json");
        if (!file.exists()) {
            return null;
        }
        try {
            return objectMapper.readTree(file);
        } catch (Exception e) {
            return null;
        }
    }

    public List<TrafficPointDto> getTrafficSeries(String tenantId, String endpoint, int minutes) {
        return trafficSeries(tenantId, endpoint, minutes, epochMinute(clock.instant()), ZoneId.systemDefault());
    }

    private List<TrafficPointDto> trafficSeries(String tenantId, String endpoint, int minutes,
                                                long currentMinute, ZoneId displayZone) {
        Map<Long, Integer> counts;
        try {
            counts = tenantTrafficService.getCountsByEpochMinute(tenantId, endpoint);
        } catch (RedisConnectionFailureException | QueryTimeoutException | RedisSystemException exception) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Traffic observations unavailable", exception);
        }
        List<TrafficPointDto> series = new ArrayList<>();
        for (int i = minutes - 1; i >= 0; i--) {
            long epochMinute = currentMinute - i;
            String label = minuteLabel(epochMinute, displayZone);
            series.add(new TrafficPointDto(label, counts.getOrDefault(epochMinute, 0)));
        }
        return series;
    }

    private ForecastData readForecast(String tenantId, String endpoint) {
        try {
            var expected = new ForecastFileIdentity(tenantId, endpoint);
            File file = new File(forecastDirectory, expected.forecastName());
            ForecastData data = forecastContract.read(file);
            return expected.equals(ForecastFileIdentity.from(data)) ? data : null;
        } catch (Exception e) {
            return null;
        }
    }

    public ForecastStatusDto getForecastStatus(String tenantId, String endpoint) {
        return forecastStatus(tenantId, endpoint, clock.instant(), ZoneId.systemDefault());
    }

    private ForecastStatusDto forecastStatus(String tenantId, String endpoint, Instant now, ZoneId displayZone) {
        ForecastData forecast = readForecast(tenantId, endpoint);
        if (forecast == null) {
            return new ForecastStatusDto("missing", null, null, null);
        }
        var freshness = forecastContract.freshness(forecast, now);
        if (freshness == ForecastContract.Freshness.INVALID) {
            return new ForecastStatusDto("missing", null, null, null);
        }
        boolean stale = freshness == ForecastContract.Freshness.STALE;
        Instant spikeAt = forecast.predictedSpikeAt();
        String minute = !stale && spikeAt != null && spikeAt.isAfter(now)
                ? MINUTE_LABEL.format(spikeAt.atZone(displayZone)) : null;
        return new ForecastStatusDto(stale ? "stale" : "ok", forecast.confidence(), minute, forecast.currentBaseline());
    }

    public ForecastOverlayDto getOverlay(String tenantId, String endpoint, int minutes) {
        Instant now = clock.instant();
        long currentMinute = epochMinute(now);
        ZoneId displayZone = ZoneId.systemDefault();
        List<TrafficPointDto> series = trafficSeries(tenantId, endpoint, minutes, currentMinute, displayZone);
        for (int i = 1; i <= 10; i++) {
            series.add(new TrafficPointDto(minuteLabel(currentMinute + i, displayZone), null));
        }
        return new ForecastOverlayDto(series, forecastStatus(tenantId, endpoint, now, displayZone));
    }

    private static long epochMinute(Instant instant) {
        return Math.floorDiv(instant.getEpochSecond(), 60);
    }

    private static String minuteLabel(long epochMinute, ZoneId displayZone) {
        return MINUTE_LABEL.format(Instant.ofEpochSecond(epochMinute * 60).atZone(displayZone));
    }
}
