package com.velocache.middleware.controller;

import com.velocache.middleware.dto.BenchmarkMetricsSnapshot;
import com.velocache.middleware.scheduler.CacheWarmingScheduler;
import com.velocache.middleware.service.BenchmarkMetrics;
import com.velocache.middleware.service.DashboardService;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@ConditionalOnProperty(name = "velocache.benchmark.enabled", havingValue = "true")
public class BenchmarkMetricsController {
    private final BenchmarkMetrics metrics;
    private final DashboardService dashboard;
    private final CacheWarmingScheduler warmer;

    public BenchmarkMetricsController(BenchmarkMetrics metrics, DashboardService dashboard,
                                      CacheWarmingScheduler warmer) {
        this.metrics = metrics;
        this.dashboard = dashboard;
        this.warmer = warmer;
    }

    @GetMapping("/api/dashboard/benchmark-metrics")
    public ResponseEntity<BenchmarkMetricsSnapshot> snapshot(@RequestParam String tenantId) {
        if (!metrics.isAllowed(tenantId)) {
            return ResponseEntity.notFound().build();
        }
        // Micrometer and the scheduler are sampled separately from the synchronized counters.
        var stats = dashboard.getCacheStats(tenantId);
        var cache = new BenchmarkMetricsSnapshot.Cache(stats.getHits(), stats.getMisses());
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(metrics.snapshot(tenantId, warmer.isWarmingEnabled(), cache));
    }
}
