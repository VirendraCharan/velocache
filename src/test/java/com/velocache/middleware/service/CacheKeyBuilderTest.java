package com.velocache.middleware.service;

import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Duration;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CacheKeyBuilderTest {
    @Test
    void independentlyEncodesEachCacheKeyComponent() {
        var keys = new CacheKeyBuilder();
        org.junit.jupiter.api.Assertions.assertNotEquals(keys.build("a:b", "c"), keys.build("a", "b:c"));
        assertEquals("velocache:cache-v2:41c3a9:2f3a42", keys.build("Aé", "/:B"));
        assertEquals("velocache:cache-v2:4165cc81:2f3a42", keys.build("Ae\u0301", "/:B"));
        assertEquals("velocache:cache-v2:613a62:63", keys.build("a:b", "c"));
        assertEquals("velocache:cache-v2:61:623a63", keys.build("a", "b:c"));
    }

    @Test
    void rejectsMalformedUtf16InEitherComponent() {
        var keys = new CacheKeyBuilder();
        assertThrows(IllegalArgumentException.class, () -> keys.build("a\ud800", "/item"));
        assertThrows(IllegalArgumentException.class, () -> keys.build("a", "/item\udc00"));
    }

    @Test
    void defaultTtlSupportsBothInclusiveBoundaries() {
        CacheKeyBuilder builder = builderWithTtl(120);

        assertEquals(Duration.ofSeconds(108), builder.shelfLife(maximum -> maximum));
        assertEquals(Duration.ofSeconds(120), builder.shelfLife(maximum -> 0));
    }

    @Test
    void customPositiveBaseUsesItsOwnDownwardRange() {
        CacheKeyBuilder builder = builderWithTtl(37);

        assertEquals(Duration.ofSeconds(34), builder.shelfLife(maximum -> maximum));
        assertEquals(Duration.ofSeconds(37), builder.shelfLife(maximum -> 0));
        assertWithinBounds(builder, 37);
    }

    @Test
    void zeroAndNegativeTtlsUseTheExisting120SecondFallback() {
        for (long configuredTtl : new long[]{0, -1, Long.MIN_VALUE}) {
            CacheKeyBuilder builder = builderWithTtl(configuredTtl);

            assertEquals(Duration.ofSeconds(108), builder.shelfLife(maximum -> maximum));
            assertEquals(Duration.ofSeconds(120), builder.shelfLife(maximum -> 0));
            assertWithinBounds(builder, 120);
        }
    }

    @Test
    void smallPositiveTtlsStayPositiveAndUnchanged() {
        for (long ttl : new long[]{1, 9}) {
            CacheKeyBuilder builder = builderWithTtl(ttl);

            assertEquals(Duration.ofSeconds(ttl), builder.shelfLife(maximum -> maximum));
            assertEquals(Duration.ofSeconds(ttl), builder.shelfLife(maximum -> 0));
            assertWithinBounds(builder, ttl);
        }
    }

    @Test
    void veryLargePositiveTtlUsesSafeIntegerBounds() {
        CacheKeyBuilder builder = builderWithTtl(Long.MAX_VALUE);
        long maximumReduction = Long.MAX_VALUE / 10;

        assertEquals(Duration.ofSeconds(Long.MAX_VALUE - maximumReduction),
                builder.shelfLife(maximum -> maximum));
        assertEquals(Duration.ofSeconds(Long.MAX_VALUE), builder.shelfLife(maximum -> 0));
        assertWithinBounds(builder, Long.MAX_VALUE);
    }

    @Test
    void selectorCannotReturnAValueOutsideTheInclusiveReductionRange() {
        CacheKeyBuilder builder = builderWithTtl(120);

        assertThrows(IllegalArgumentException.class, () -> builder.shelfLife(maximum -> -1));
        assertThrows(IllegalArgumentException.class, () -> builder.shelfLife(maximum -> maximum + 1));
    }

    private static CacheKeyBuilder builderWithTtl(long ttlSeconds) {
        CacheKeyBuilder builder = new CacheKeyBuilder();
        ReflectionTestUtils.setField(builder, "shelfLifeSeconds", ttlSeconds);
        return builder;
    }

    private static void assertWithinBounds(CacheKeyBuilder builder, long baseTtl) {
        Duration lower = builder.shelfLife(maximum -> maximum);
        Duration upper = builder.shelfLife(maximum -> 0);

        assertTrue(lower.compareTo(Duration.ZERO) > 0);
        assertTrue(upper.compareTo(Duration.ZERO) > 0);
        assertTrue(lower.compareTo(Duration.ofSeconds(baseTtl)) <= 0);
        assertTrue(upper.compareTo(Duration.ofSeconds(baseTtl)) <= 0);
    }
}
