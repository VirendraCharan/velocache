package com.velocache.middleware.service;

import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.core.ScanOptions;
import org.springframework.data.redis.core.ZSetOperations;
import org.springframework.data.redis.core.Cursor;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Service;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Clock;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;

@Service
public class TenantTrafficService {
    private static final long WINDOW_MS = 15 * 60_000; // 15 minutes
    private static final DefaultRedisScript<Long> RECORD_TRAFFIC_SCRIPT = new DefaultRedisScript<>("""
            local function isSafeInteger(value)
                return value and string.match(value, '^%-?%d+$')
                    and math.abs(tonumber(value)) <= 9007199254740991
            end
            if #KEYS ~= 1 or KEYS[1] == '' or #ARGV ~= 4
                or not isSafeInteger(ARGV[1]) or not isSafeInteger(ARGV[2])
                or tonumber(ARGV[2]) >= tonumber(ARGV[1])
                or not isSafeInteger(ARGV[3]) or tonumber(ARGV[3]) <= 0
                or ARGV[4] == '' then
                return redis.error_reply('Invalid traffic recording arguments')
            end
            redis.call('ZADD', KEYS[1], ARGV[1], ARGV[4])
            redis.call('ZREMRANGEBYSCORE', KEYS[1], '-inf', ARGV[2])
            return redis.call('PEXPIRE', KEYS[1], ARGV[3])
            """, Long.class);
    private static final Logger logger = LoggerFactory.getLogger(TenantTrafficService.class);

    @Autowired
    private MeterRegistry meterRegistry;

    public void recordCacheHit(String tenantId) {
        meterRegistry.counter("cache_hit_total", "tenant", tenantId).increment();
    }

    public void recordCacheMiss(String tenantId) {
        meterRegistry.counter("cache_miss_total", "tenant", tenantId).increment();
    }
    @Autowired
    private RedisTemplate<String, Object> redisTemplate;
    @Autowired
    private Clock clock;

    public void recordRequest(String tenantId, String endpoint) {
        String key = TelemetryKey.encode(tenantId, endpoint);
        long now = clock.millis();

        try {
            redisTemplate.execute(RECORD_TRAFFIC_SCRIPT, List.of(key), Long.toString(now),
                    Long.toString(now - WINDOW_MS), Long.toString(WINDOW_MS), UUID.randomUUID().toString());
        } catch (Exception e) {
            logger.warn("Traffic tracking failed ({})", e.getClass().getName());
        }
    }

    public Set<ZSetOperations.TypedTuple<Object>> getRecentEntries(String tenantId, String endpoint) {
        String key = TelemetryKey.encode(tenantId, endpoint);
        long cutoff = clock.millis() - WINDOW_MS;
        // Spring's score bounds are inclusive. Start at the next representable score.
        return redisTemplate.opsForZSet().rangeByScoreWithScores(key, Math.nextUp((double) cutoff),
                Double.POSITIVE_INFINITY);
    }

    public Map<Long, Integer> getCountsByEpochMinute(String tenantId, String endpoint) {
        Set<ZSetOperations.TypedTuple<Object>> entries = getRecentEntries(tenantId, endpoint);
        Map<Long, Integer> countsByMinute = new TreeMap<>();

        for (ZSetOperations.TypedTuple<Object> entry : entries) {
            long timestampMs = entry.getScore().longValue();
            long epochMinute = Math.floorDiv(timestampMs, 60_000L);
            countsByMinute.merge(epochMinute, 1, Integer::sum);
        }

        return countsByMinute;
    }
    public Set<String> getAllTrafficKeys() {
        Set<String> keys = new HashSet<>();
        ScanOptions options = ScanOptions.scanOptions()
                .match(TelemetryKey.PATTERN)
                .count(100)
                .build();

        try (Cursor<String> cursor = redisTemplate.scan(options)) {
            while (cursor.hasNext()) {
                keys.add(cursor.next());
            }
        } catch (Exception e) {
            logger.warn("Redis key scan failed ({})", e.getClass().getName());
            return new HashSet<>();
        }
        return keys;
    }
}
