package com.velocache.middleware.service;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.api.parallel.Resources;
import org.springframework.data.redis.core.DefaultTypedTuple;
import org.springframework.data.redis.core.ZSetOperations;

import java.time.Instant;
import java.time.ZoneOffset;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.TimeZone;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.spy;

@ResourceLock(Resources.TIME_ZONE)
class TenantTrafficTimeTest {
    @Test
    void preservesConsecutiveEpochMinutesAcrossMidnight() {
        String tenant = "synthetic";
        String endpoint = "/api/data";
        Instant start = Instant.parse("2026-12-31T23:58:00Z");
        List<Integer> counts = List.of(1, 10, 1, 10, 1);
        Set<ZSetOperations.TypedTuple<Object>> scores = new LinkedHashSet<>();
        for (int minute = 0; minute < counts.size(); minute++) {
            double score = start.plusSeconds(60L * minute).toEpochMilli();
            for (int request = 0; request < counts.get(minute); request++) {
                scores.add(new DefaultTypedTuple<>("request-" + minute + "-" + request, score));
            }
        }

        TenantTrafficService service = spy(new TenantTrafficService());
        doReturn(scores).when(service).getRecentEntries(tenant, endpoint);

        TimeZone previousZone = TimeZone.getDefault();
        try {
            TimeZone.setDefault(TimeZone.getTimeZone(ZoneOffset.UTC));
            var buckets = service.getCountsByEpochMinute(tenant, endpoint);
            assertEquals(counts, List.copyOf(buckets.values()), "ordered bucket counts");
            assertEquals(
                    List.of(29979358L, 29979359L, 29979360L, 29979361L, 29979362L),
                    List.copyOf(buckets.keySet()),
                    "ordered UTC epoch-minute keys"
            );
        } finally {
            TimeZone.setDefault(previousZone);
        }
    }

    @Test
    void ordersScoresAndKeepsSameClockMinuteOnDifferentDatesSeparate() {
        TenantTrafficService service = spy(new TenantTrafficService());
        Set<ZSetOperations.TypedTuple<Object>> scores = new LinkedHashSet<>();
        scores.add(new DefaultTypedTuple<>("jan-1", 1798761720000d));
        scores.add(new DefaultTypedTuple<>("dec-31-late", 1798675379999d));
        scores.add(new DefaultTypedTuple<>("dec-31-start", 1798675320000d));
        doReturn(scores).when(service).getRecentEntries("synthetic", "/api/data");

        var buckets = service.getCountsByEpochMinute("synthetic", "/api/data");
        assertEquals(List.of(29977922L, 29979362L), List.copyOf(buckets.keySet()));
        assertEquals(List.of(2, 1), List.copyOf(buckets.values()));
    }
}
