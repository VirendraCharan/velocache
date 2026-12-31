package com.velocache.middleware.dto;

import java.time.Instant;

public record ForecastData(
        String tenantId,
        String endpoint,
        Instant generatedAt,
        Instant latestObservedAt,
        Instant predictedSpikeAt,
        String confidence,
        String method,
        Double currentBaseline
) {
}
