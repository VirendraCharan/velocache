package com.velocache.middleware.service;

import com.velocache.middleware.dto.BenchmarkMetricsSnapshot;
import com.velocache.middleware.dto.BenchmarkMetricsSnapshot.Cache;
import com.velocache.middleware.dto.BenchmarkMetricsSnapshot.Origin;
import com.velocache.middleware.dto.BenchmarkMetricsSnapshot.Warming;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

@Component
public class BenchmarkMetrics {
    private static final int MAX_TENANTS = 16;
    private final UUID processId = UUID.randomUUID();
    private final Map<String, TenantCounters> tenants;

    public BenchmarkMetrics(@Value("${velocache.benchmark.enabled:false}") boolean enabled,
                            @Value("${velocache.benchmark.tenants:}") String allowed) {
        if (!enabled) {
            tenants = Map.of();
            return;
        }
        String[] ids = allowed.split(",", MAX_TENANTS + 1);
        if (ids.length > MAX_TENANTS) {
            throw new IllegalArgumentException("At most 16 benchmark tenants are allowed");
        }
        Map<String, TenantCounters> counters = new HashMap<>();
        for (String id : ids) {
            if (!id.matches("[A-Za-z0-9][A-Za-z0-9_-]{0,63}") || counters.containsKey(id)) {
                throw new IllegalArgumentException("Expected unique, valid benchmark tenant IDs");
            }
            counters.put(id, new TenantCounters());
        }
        tenants = Map.copyOf(counters);
    }

    public boolean isAllowed(String tenant) {
        return tenant != null && tenants.containsKey(tenant);
    }

    public BenchmarkMetricsSnapshot snapshot(String tenant, boolean warmingEnabled, Cache cache) {
        if (!isAllowed(tenant)) {
            throw new IllegalArgumentException("Unknown benchmark tenant");
        }
        return tenants.get(tenant).snapshot(processId, tenant, warmingEnabled, cache);
    }

    void originStarted(String tenant, OriginSource source) {
        TenantCounters counters = tenants.get(tenant);
        if (counters != null) counters.start(source);
    }

    void originFinished(String tenant, OriginSource source, boolean success) {
        TenantCounters counters = tenants.get(tenant);
        if (counters != null) counters.finish(source, success);
    }

    public void warmingStarted(String tenant) {
        TenantCounters counters = tenants.get(tenant);
        if (counters != null) counters.startWarming();
    }

    public void warmingFinished(String tenant, boolean written) {
        TenantCounters counters = tenants.get(tenant);
        if (counters != null) counters.finishWarming(written);
    }

    // One monitor guards all transitions and copies for this tenant only.
    private static final class TenantCounters {
        private final EnumMap<OriginSource, Counts> origins = new EnumMap<>(OriginSource.class);
        private final Counts warming = new Counts();

        TenantCounters() {
            for (OriginSource source : OriginSource.values()) origins.put(source, new Counts());
        }

        synchronized void start(OriginSource source) {
            origins.get(source).attempts++;
        }

        synchronized void finish(OriginSource source, boolean success) {
            origins.get(source).finish(success);
        }

        synchronized void startWarming() {
            warming.attempts++;
        }

        synchronized void finishWarming(boolean written) {
            warming.finish(written);
        }

        synchronized BenchmarkMetricsSnapshot snapshot(UUID processId, String tenant, boolean enabled, Cache cache) {
            EnumMap<OriginSource, Origin> copy = new EnumMap<>(OriginSource.class);
            origins.forEach((source, c) -> copy.put(source,
                    new Origin(c.attempts, c.successes, c.failures, c.inFlight())));
            Warming writes = new Warming(warming.attempts, warming.successes, warming.failures, warming.inFlight());
            return new BenchmarkMetricsSnapshot(1, processId, Instant.now(), tenant, enabled, cache, copy, writes);
        }
    }

    private static final class Counts {
        long attempts;
        long successes;
        long failures;

        void finish(boolean success) {
            if (success) successes++;
            else failures++;
        }

        long inFlight() {
            return attempts - successes - failures;
        }
    }
}
