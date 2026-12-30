package com.velocache.middleware.dto;

import com.velocache.middleware.service.OriginSource;

import java.time.Instant;
import java.util.Map;
import java.util.UUID;

public record BenchmarkMetricsSnapshot(int schemaVersion, UUID processId, Instant capturedAtUtc,
                                       String tenantId, boolean warmingEnabled, Cache cache,
                                       Map<OriginSource, Origin> origin, Warming warming) {
    public BenchmarkMetricsSnapshot {
        origin = Map.copyOf(origin);
    }

    public record Cache(long hits, long misses) {}
    public record Origin(long attempts, long successes, long failures, long inFlight) {}
    public record Warming(long attempts, long writeSuccesses, long failures, long inFlight) {}
}
