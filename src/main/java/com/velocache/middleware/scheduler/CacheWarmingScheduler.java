package com.velocache.middleware.scheduler;

import com.velocache.middleware.service.BenchmarkMetrics;
import com.velocache.middleware.service.ForecastContract;
import com.velocache.middleware.service.OriginSource;
import com.velocache.middleware.service.WarmingEventLog;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import com.velocache.middleware.service.CacheKeyBuilder;
import org.springframework.data.redis.core.StringRedisTemplate;
import com.velocache.middleware.service.OriginService;
import org.springframework.beans.factory.annotation.Value;

import com.velocache.middleware.service.ForecastFileIdentity;
import java.io.File;
import java.time.Clock;
import java.time.Instant;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

@Component
public class CacheWarmingScheduler {
    @Autowired
    private BenchmarkMetrics metrics;
    @Autowired
    private ForecastContract forecastContract;
    @Autowired
    private Clock clock;
    @Autowired
    private CacheKeyBuilder cacheKeyBuilder;
    @Autowired
    private WarmingEventLog warmingEventLog;
    @Autowired
    private StringRedisTemplate stringRedisTemplate;
    private static final Logger logger = LoggerFactory.getLogger(CacheWarmingScheduler.class);
    @Value("${velocache.forecast-directory:forecaster/v3}")
    private File forecastDirectory;
    private static final int WARM_LEAD_SECONDS = 60;
    private static final String CACHEABLE_ENDPOINT = "/api/data";
    private record WarmingClaim(ForecastFileIdentity identity, Instant spikeAt) {}
    private final Set<WarmingClaim> warmedForecasts = ConcurrentHashMap.newKeySet();
    @Value("${velocache.warming.enabled:true}")
    private volatile boolean warmingEnabled;

    public boolean isWarmingEnabled() {
        return warmingEnabled;
    }

    public void setWarmingEnabled(boolean enabled) {
        warmingEnabled = enabled;
        warmedForecasts.clear();
    }

    @Scheduled(fixedDelay = 30000)
    public void warmCache() {
        if (!warmingEnabled) {
            return;
        }
        Instant now = clock.instant();
        Instant cleanupBefore = now.minusSeconds(120);
        warmedForecasts.removeIf(claim -> claim.spikeAt().isBefore(cleanupBefore));
        logger.info("checking forecast...");

        File[] files = forecastDirectory.listFiles((dir, name) -> name.matches("[0-9a-f]{64}-forecast[.]json"));
        if (files == null) {
            return;
        }

        for (File file : files) {
            WarmingClaim claimed = null;
            try {
                var forecast = forecastContract.read(file);
                logger.info("Read forecast: tenant={} endpoint={} spike={} confidence={}",
                        forecast.tenantId(), forecast.endpoint(), forecast.predictedSpikeAt(), forecast.confidence());
                if (!"high".equals(forecast.confidence()) || !"rhythm".equals(forecast.method())
                        || !CACHEABLE_ENDPOINT.equals(forecast.endpoint())) {
                    continue;
                }
                var freshness = forecastContract.freshness(forecast, now);
                if (freshness != ForecastContract.Freshness.VALID) {
                    logger.warn("Skipping forecast {} with {} freshness", file.getName(), freshness);
                    continue;
                }
                Instant spikeAt = forecast.predictedSpikeAt();
                if (!spikeAt.isAfter(now) || spikeAt.isAfter(now.plusSeconds(WARM_LEAD_SECONDS))) {
                    continue;
                }
                WarmingClaim claim = new WarmingClaim(ForecastFileIdentity.from(forecast), spikeAt);
                if (!warmedForecasts.add(claim)) {
                    continue;
                }
                claimed = claim;
                logger.info("SPIKE SOON: tenant={} endpoint={} at {}", forecast.tenantId(), forecast.endpoint(), spikeAt);
                if (!spikeAt.isAfter(clock.instant())) {
                    warmedForecasts.remove(claim);
                    continue;
                }
                warm(forecast.tenantId(), forecast.endpoint());
            } catch (Exception e) {
                if (claimed != null) {
                    warmedForecasts.remove(claimed);
                }
                logger.warn("Could not read {}: {}", file.getName(), e.getClass().getSimpleName());
            }
        }
    }
    private void warm(String tenantId, String endpoint) {
        metrics.warmingStarted(tenantId);
        boolean written = false;
        String key;
        try {
            key = cacheKeyBuilder.build(tenantId, endpoint);
            String value = originService.fetch(tenantId, endpoint, OriginSource.PREDICTIVE);
            stringRedisTemplate.opsForValue().set(key, value, cacheKeyBuilder.shelfLife());
            written = true;
        } finally {
            metrics.warmingFinished(tenantId, written);
        }
        logger.info("WARMED key={}", key);
        warmingEventLog.record(tenantId, endpoint, "predicted");
    }
    @Autowired
    private OriginService originService;
}
