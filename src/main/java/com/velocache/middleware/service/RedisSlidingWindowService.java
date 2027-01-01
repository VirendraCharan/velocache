package com.velocache.middleware.service;

import com.velocache.middleware.config.RateLimitProperties;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Service;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

@Service
public class RedisSlidingWindowService {
    private static final Logger logger = LoggerFactory.getLogger(RedisSlidingWindowService.class);

    private static final long WARNING_INTERVAL_NANOS = Duration.ofMinutes(1).toNanos();
    private static final AtomicLong LAST_WARNING = new AtomicLong(System.nanoTime() - WARNING_INTERVAL_NANOS);
    private static final AtomicBoolean AWAITING_VALID_RESULT = new AtomicBoolean();

    static final String LUA_SCRIPT = """
            local function positiveInteger(value, max)
                return value and string.match(value, '^%d+$')
                    and tonumber(value) > 0 and tonumber(value) <= max
            end
            if #KEYS ~= 1 or KEYS[1] == '' or #ARGV ~= 3
                or not positiveInteger(ARGV[1], 4503599627370495)
                or not positiveInteger(ARGV[2], 2147483647) or ARGV[3] == '' then
                return redis.error_reply('Invalid rate-limit arguments')
            end

            local time = redis.call('TIME')
            local now = tonumber(time[1]) * 1000 + math.floor(tonumber(time[2]) / 1000)
            local window = tonumber(ARGV[1])
            redis.call('ZREMRANGEBYSCORE', KEYS[1], '-inf', string.format('%.0f', now - window))
            if redis.call('ZCARD', KEYS[1]) >= tonumber(ARGV[2]) then
                return 0
            end
            redis.call('ZADD', KEYS[1], string.format('%.0f', now), ARGV[3])
            redis.call('PEXPIRE', KEYS[1], string.format('%.0f', window * 2))
            return 1
            """;

    private static final DefaultRedisScript<Long> RATE_LIMIT_SCRIPT =
            new DefaultRedisScript<>(LUA_SCRIPT, Long.class);

    private final RedisTemplate<String, Object> redisTemplate;
    private final RateLimitProperties properties;

    public RedisSlidingWindowService(RedisTemplate<String, Object> redisTemplate, RateLimitProperties properties) {
        this.redisTemplate = redisTemplate;
        this.properties = properties;
    }

    public enum Decision { ALLOWED, EXHAUSTED, UNAVAILABLE }

    public enum IdentityKind {
        TENANT("tenant"), IP("ip");

        private final String keyPart;

        IdentityKind(String keyPart) {
            this.keyPart = keyPart;
        }
    }

    public Decision check(IdentityKind kind, String identity, String endpoint) {
        String key = redisKey(kind, identity, endpoint);
        int limit = kind == IdentityKind.TENANT ? properties.limitForTenant(identity) : properties.defaultLimit();
        Long result;
        try {
            result = redisTemplate.execute(RATE_LIMIT_SCRIPT, List.of(key),
                    Long.toString(properties.windowMillis()), Integer.toString(limit), UUID.randomUUID().toString());
        } catch (RuntimeException exception) {
            return unavailable(exception.getClass().getSimpleName());
        }
        if (result == null || (result != 0 && result != 1)) {
            return unavailable("unexpected script result");
        }
        if (AWAITING_VALID_RESULT.get() && AWAITING_VALID_RESULT.compareAndSet(true, false)) {
            logger.info("Rate limiter received a valid Redis decision after an unavailable check");
        }
        return result == 1 ? Decision.ALLOWED : Decision.EXHAUSTED;
    }

    static String redisKey(IdentityKind kind, String identity, String endpoint) {
        return "velocache:ratelimit-v2:" + kind.keyPart + ":" + hex(identity) + ":" + hex(endpoint);
    }

    private static String hex(String value) {
        return HexFormat.of().formatHex(value.getBytes(StandardCharsets.UTF_8));
    }

    private static Decision unavailable(String reason) {
        long previous = LAST_WARNING.get();
        long now = System.nanoTime();
        if (now - previous >= WARNING_INTERVAL_NANOS && LAST_WARNING.compareAndSet(previous, now)) {
            logger.warn("Rate limiter Redis check unavailable ({})", reason);
            AWAITING_VALID_RESULT.set(true);
        }
        return Decision.UNAVAILABLE;
    }
}
