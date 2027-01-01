package com.velocache.middleware.service;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.HexFormat;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.LongUnaryOperator;

@Component
public class CacheKeyBuilder {
    @Value("${velocache.cache.shelf-life-seconds:120}")
    private long shelfLifeSeconds = 120;

    public Duration shelfLife() {
        return shelfLife(maximumReduction -> ThreadLocalRandom.current().nextLong(maximumReduction + 1));
    }

    Duration shelfLife(LongUnaryOperator reductionSelector) {
        long effectiveBaseTtl = shelfLifeSeconds > 0 ? shelfLifeSeconds : 120;
        long maximumReduction = effectiveBaseTtl / 10;
        long reduction = reductionSelector.applyAsLong(maximumReduction);
        if (reduction < 0 || reduction > maximumReduction) {
            throw new IllegalArgumentException("TTL reduction must be between zero and the maximum reduction");
        }
        return Duration.ofSeconds(effectiveBaseTtl - reduction);
    }

    public String build(String tenantId, String endpoint) {
        return "velocache:cache-v2:" + encode(tenantId) + ":" + encode(endpoint);
    }

    private static String encode(String value) {
        if (value == null || !StandardCharsets.UTF_8.newEncoder().canEncode(value)) {
            throw new IllegalArgumentException("Invalid cache identity component");
        }
        return HexFormat.of().formatHex(value.getBytes(StandardCharsets.UTF_8));
    }
}
