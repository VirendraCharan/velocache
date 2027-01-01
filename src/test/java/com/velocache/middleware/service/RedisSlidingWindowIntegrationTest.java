package com.velocache.middleware.service;

import com.velocache.middleware.config.RateLimitProperties;
import com.velocache.middleware.config.RedisConfig;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.data.redis.core.script.RedisScript;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static com.velocache.middleware.service.RedisSlidingWindowService.Decision.*;
import static com.velocache.middleware.service.RedisSlidingWindowService.IdentityKind.*;
import static com.velocache.middleware.service.RedisSlidingWindowService.redisKey;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

@Testcontainers
class RedisSlidingWindowIntegrationTest {
    private static final String URI = "/api/data";
    private static final long FIXED_NOW = 2_000_000;
    private static final DefaultRedisScript<Long> REDIS_TIME = new DefaultRedisScript<>(
            "local t=redis.call('TIME'); return tonumber(t[1])*1000+math.floor(tonumber(t[2])/1000)", Long.class);

    @Container
    private static final GenericContainer<?> REDIS = new GenericContainer<>(DockerImageName.parse("redis:7-alpine"))
            .withExposedPorts(6379);
    private static LettuceConnectionFactory firstFactory;
    private static LettuceConnectionFactory secondFactory;
    private static RedisTemplate<String, Object> first;
    private static RedisTemplate<String, Object> second;

    @BeforeAll
    static void connect() {
        firstFactory = new LettuceConnectionFactory(REDIS.getHost(), REDIS.getMappedPort(6379));
        secondFactory = new LettuceConnectionFactory(REDIS.getHost(), REDIS.getMappedPort(6379));
        first = template(firstFactory);
        second = template(secondFactory);
    }

    private static RedisTemplate<String, Object> template(LettuceConnectionFactory factory) {
        factory.afterPropertiesSet();
        var template = new RedisConfig().redisTemplate(factory);
        template.afterPropertiesSet();
        return template;
    }

    @AfterAll
    static void disconnect() {
        if (firstFactory != null) {
            firstFactory.destroy();
        }
        if (secondFactory != null) {
            secondFactory.destroy();
        }
    }

    @Test
    void productionUsesRedisTimeAndRejectionDoesNotInsertOrRefreshTtl() {
        var limiter = new RedisSlidingWindowService(first, policy(2));
        String tenant = UUID.randomUUID().toString();
        String key = redisKey(TENANT, tenant, URI);
        long before = first.execute(REDIS_TIME, List.of());
        assertEquals(ALLOWED, limiter.check(TENANT, tenant, URI));
        assertEquals(ALLOWED, limiter.check(TENANT, tenant, URI));
        long after = first.execute(REDIS_TIME, List.of());
        var entries = first.opsForZSet().rangeWithScores(key, 0, -1);
        assertEquals(2, entries.size());
        entries.forEach(entry -> assertTrue(entry.getScore() >= before && entry.getScore() <= after));
        long ttl = first.getExpire(key, TimeUnit.MILLISECONDS);
        assertTrue(ttl > 0 && ttl <= 120_000);
        long observedAt = first.execute(REDIS_TIME, List.of());
        assertTrue(ttl >= 120_000 - (observedAt - before), "TTL should cover two windows less elapsed Redis time");
        assertTrue(first.expire(key, Duration.ofSeconds(15)));
        assertEquals(EXHAUSTED, limiter.check(TENANT, tenant, URI));
        assertEquals(2L, first.opsForZSet().zCard(key));
        assertEquals(entries, first.opsForZSet().rangeWithScores(key, 0, -1));
        long afterDenial = first.getExpire(key, TimeUnit.MILLISECONDS);
        assertTrue(afterDenial > 0 && afterDenial <= 15_000);
    }

    @Test
    void prunesAtAndBeyondCutoffAndKeepsOneMillisecondInside() {
        var script = fixedTimeScript();
        String key = redisKey(TENANT, UUID.randomUUID().toString(), URI);
        first.opsForZSet().add(key, "inside", FIXED_NOW - 999);
        first.opsForZSet().add(key, "edge", FIXED_NOW - 1_000);
        first.opsForZSet().add(key, "outside", FIXED_NOW - 1_001);
        assertEquals(1L, first.execute(script, List.of(key), "1000", "2", "new"));
        assertEquals(List.of("inside", "new"), new ArrayList<>(first.opsForZSet().range(key, 0, -1)));
        assertEquals(0L, first.execute(script, List.of(key), "1000", "2", "rejection"));
        assertEquals(2L, first.opsForZSet().zCard(key));
    }

    @Test
    void invalidLuaArgumentsDoNotPruneInsertOrSetExpiration() {
        var script = fixedTimeScript();
        String key = redisKey(TENANT, UUID.randomUUID().toString(), URI);
        first.opsForZSet().add(key, "old", 1);
        for (List<String> args : List.of(List.of("0", "2", "new"), List.of("1000", "0", "new"),
                List.of("4503599627370496", "2", "new"), List.of("1000", "2", ""))) {
            assertThrows(org.springframework.dao.DataAccessException.class,
                    () -> first.execute(script, List.of(key), args.toArray()));
            assertEquals(List.of("old"), new ArrayList<>(first.opsForZSet().range(key, 0, -1)));
            assertEquals(-1L, first.getExpire(key, TimeUnit.MILLISECONDS));
        }
    }

    @Test
    void concurrentDecisionsShareOneQuotaAcrossTwoProductionLimiters() throws Exception {
        var firstLimiter = new RedisSlidingWindowService(first, policy(8));
        var secondLimiter = new RedisSlidingWindowService(second, policy(8));
        String tenant = UUID.randomUUID().toString();
        assertEquals(8, concurrentAdmissions(i -> () -> {
            var decision = (i % 2 == 0 ? firstLimiter : secondLimiter).check(TENANT, tenant, URI);
            assertTrue(decision == ALLOWED || decision == EXHAUSTED);
            return decision == ALLOWED;
        }));
        assertEquals(EXHAUSTED, secondLimiter.check(TENANT, tenant, URI));
        assertEquals(8L, first.opsForZSet().zCard(redisKey(TENANT, tenant, URI)));
    }

    @Test
    void simultaneousIdenticalScoresRetainEachAdmittedUuidMember() throws Exception {
        var script = fixedTimeScript();
        String key = redisKey(TENANT, UUID.randomUUID().toString(), URI);
        assertEquals(8, concurrentAdmissions(i -> () -> {
            Long result = (i % 2 == 0 ? first : second).execute(
                    script, List.of(key), "60000", "8", UUID.randomUUID().toString());
            assertNotNull(result);
            assertTrue(result == 0 || result == 1);
            return result == 1;
        }));
        assertEquals(8L, first.opsForZSet().count(key, FIXED_NOW, FIXED_NOW));
        assertEquals(8L, first.opsForZSet().zCard(key));
    }

    @Test
    void isolatedKeysForDelimitersTenantIpUriCaseAndUnicode() {
        var limiter = new RedisSlidingWindowService(first, policy(1));
        String address = "2001:db8::" + UUID.randomUUID();
        assertEquals("velocache:ratelimit-v2:tenant:413ac3a9:2f78", redisKey(TENANT, "A:é", "/x"));
        assertEquals(ALLOWED, limiter.check(TENANT, address, URI));
        assertEquals(ALLOWED, limiter.check(IP, address, URI));
        assertEquals(ALLOWED, limiter.check(IP, address, "/api/track"));
        assertEquals(EXHAUSTED, limiter.check(IP, address, URI));
        assertEquals(ALLOWED, limiter.check(TENANT, address, "/x:" + URI));
        assertEquals(ALLOWED, limiter.check(TENANT, address + ":/x", URI));
        assertEquals(ALLOWED, limiter.check(TENANT, address + "É", URI));
        assertEquals(ALLOWED, limiter.check(TENANT, address + "é", URI));
        assertEquals(ALLOWED, limiter.check(TENANT, address + "e\u0301", URI));
    }

    @Test
    void onlyTheExactTenantGetsAnOverride() {
        String tenant = "Team:é-" + UUID.randomUUID();
        var properties = new RateLimitProperties(1, Duration.ofMinutes(1),
                List.of(new RateLimitProperties.TenantOverride(tenant, 2)));
        var limiter = new RedisSlidingWindowService(first, properties);
        assertEquals(ALLOWED, limiter.check(TENANT, tenant, URI));
        assertEquals(ALLOWED, limiter.check(TENANT, tenant, URI));
        assertEquals(EXHAUSTED, limiter.check(TENANT, tenant, URI));
        assertEquals(ALLOWED, limiter.check(TENANT, tenant + "x", URI));
        assertEquals(EXHAUSTED, limiter.check(TENANT, tenant + "x", URI));
        assertEquals(ALLOWED, limiter.check(IP, tenant, URI));
        assertEquals(EXHAUSTED, limiter.check(IP, tenant, URI));
    }

    @Test
    @SuppressWarnings("unchecked")
    void admissionResumesWithRetainedBucketOrWithAbsentState() {
        var properties = policy(1);
        var healthy = new RedisSlidingWindowService(first, properties);
        String retained = UUID.randomUUID().toString();
        String absent = UUID.randomUUID().toString();
        assertEquals(ALLOWED, healthy.check(TENANT, retained, URI));
        RedisTemplate<String, Object> offline = mock();
        when(offline.execute(any(RedisScript.class), anyList(), any(Object[].class)))
                .thenThrow(new RedisConnectionFailureException("fixture"));
        var unavailable = new RedisSlidingWindowService(offline, properties);
        assertEquals(UNAVAILABLE, unavailable.check(TENANT, retained, URI));
        assertEquals(UNAVAILABLE, unavailable.check(TENANT, absent, URI));
        assertFalse(first.hasKey(redisKey(TENANT, absent, URI)));
        var recovered = new RedisSlidingWindowService(second, properties);
        assertEquals(EXHAUSTED, recovered.check(TENANT, retained, URI));
        assertEquals(ALLOWED, recovered.check(TENANT, absent, URI));
        assertEquals(EXHAUSTED, recovered.check(TENANT, absent, URI));
    }

    private static RateLimitProperties policy(int limit) {
        return new RateLimitProperties(limit, Duration.ofMinutes(1), null);
    }

    private static DefaultRedisScript<Long> fixedTimeScript() {
        String productionTime = "local time = redis.call('TIME')";
        assertTrue(RedisSlidingWindowService.LUA_SCRIPT.contains(productionTime));
        return new DefaultRedisScript<>(RedisSlidingWindowService.LUA_SCRIPT.replace(productionTime,
                "local time = { '2000', '0' }"), Long.class);
    }

    private long concurrentAdmissions(java.util.function.IntFunction<Callable<Boolean>> call) throws Exception {
        int callers = 16;
        var ready = new CountDownLatch(callers);
        var start = new CountDownLatch(1);
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var futures = new ArrayList<java.util.concurrent.Future<Boolean>>();
            for (int i = 0; i < callers; i++) {
                var operation = call.apply(i);
                futures.add(executor.submit(() -> {
                    ready.countDown();
                    assertTrue(start.await(5, TimeUnit.SECONDS));
                    return operation.call();
                }));
            }
            boolean allReady = ready.await(5, TimeUnit.SECONDS);
            start.countDown();
            assertTrue(allReady);
            int admitted = 0;
            for (var future : futures) {
                if (future.get(5, TimeUnit.SECONDS)) {
                    admitted++;
                }
            }
            return admitted;
        }
    }
}
