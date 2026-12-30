package com.velocache.middleware.service;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;

@Service
public class CacheAsideService {
    private static final Logger logger = LoggerFactory.getLogger(CacheAsideService.class);

    @Autowired
    private CacheKeyBuilder cacheKeyBuilder;
    @Autowired
    private StringRedisTemplate stringRedisTemplate;
    @Autowired
    private OriginService originService;
    @Autowired
    private TenantTrafficService trafficService;
    @Autowired
    private DemoOutageService demoOutageService;

    private final ConcurrentHashMap<String, CompletableFuture<String>> inFlightLoads = new ConcurrentHashMap<>();

    public String getOrLoad(String tenantId, String endpoint) {
        return getOrLoad(tenantId, endpoint, false);
    }

    public String getOrLoad(String tenantId, String endpoint, boolean bypassCache) {
        if (bypassCache) {
            trafficService.recordCacheMiss(tenantId);
            return originService.fetch(tenantId, endpoint, OriginSource.REQUEST_BYPASS);
        }

        if (demoOutageService.isOutage(tenantId)) {
            trafficService.recordCacheMiss(tenantId);
            return originService.fetch(tenantId, endpoint, OriginSource.REQUEST_OUTAGE);
        }

        String key = cacheKeyBuilder.build(tenantId, endpoint);

        String cached = readCachedValue(key);

        if (cached != null) {
            trafficService.recordCacheHit(tenantId);
            return cached;
        }

        trafficService.recordCacheMiss(tenantId);
        CompletableFuture<String> load = new CompletableFuture<>();
        CompletableFuture<String> existingLoad = inFlightLoads.putIfAbsent(key, load);
        if (existingLoad != null) {
            return awaitLoad(existingLoad);
        }

        try {
            String secondRead = readCachedValue(key);
            if (secondRead != null) {
                load.complete(secondRead);
                return secondRead;
            }

            String value = originService.fetch(tenantId, endpoint, OriginSource.REQUEST_CACHE_ASIDE);
            try {
                stringRedisTemplate.opsForValue().set(key, value, cacheKeyBuilder.shelfLife());
            } catch (RuntimeException exception) {
                logger.warn("Redis cache write failed: {}", exception.getClass().getName());
            }
            load.complete(value);
            return value;
        } catch (RuntimeException | Error exception) {
            load.completeExceptionally(exception);
            throw exception;
        } finally {
            inFlightLoads.remove(key, load);
        }
    }

    private String readCachedValue(String key) {
        try {
            return stringRedisTemplate.opsForValue().get(key);
        } catch (RuntimeException exception) {
            logger.warn("Redis cache read failed: {}", exception.getClass().getName());
            return null;
        }
    }

    private String awaitLoad(CompletableFuture<String> load) {
        try {
            return load.get();
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while waiting for cache load", exception);
        } catch (ExecutionException exception) {
            Throwable cause = exception.getCause();
            if (cause instanceof RuntimeException runtimeException) {
                throw runtimeException;
            }
            if (cause instanceof Error error) {
                throw error;
            }
            throw new IllegalStateException("Cache load failed", cause);
        }
    }
}
