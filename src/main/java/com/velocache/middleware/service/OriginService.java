package com.velocache.middleware.service;

import org.springframework.stereotype.Service;

@Service
public class OriginService {
    private final BenchmarkMetrics metrics;

    public OriginService(BenchmarkMetrics metrics) {
        this.metrics = metrics;
    }

    public String fetch(String tenantId, String endpoint, OriginSource source) {
        metrics.originStarted(tenantId, source);
        boolean success = false;
        try {
            String result = simulateFetch(tenantId, endpoint);
            success = true;
            return result;
        } finally {
            metrics.originFinished(tenantId, source, success);
        }
    }

    String simulateFetch(String tenantId, String endpoint) {
        try {
            Thread.sleep(200);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        return "origin-data-for-" + tenantId + endpoint;
    }
}
