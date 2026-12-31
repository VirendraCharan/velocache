package com.velocache.middleware;

import java.time.Instant;
import java.time.format.DateTimeFormatterBuilder;

public final class ForecastFixtures {
    public static final Instant MIDNIGHT = Instant.parse("2027-01-01T00:00:00Z");
    public static final Instant WORKER_GENERATION = Instant.parse("2027-01-01T00:02:27.418Z");
    public static final String WORKER_FILENAME =
            "ff33f99ad534424fe74aedc5704bcfbe3c104f0e1c2e21eb7772bae9e26fa849-forecast.json";
    // Captured from the Python worker using the fixed year-end rollover export.
    public static final String YEAR_END_WORKER_OUTPUT = """
            {
              "schema_version": 3,
              "tenant_id": "synthetic",
              "endpoint": "/api/data",
              "latest_observed_at": "2027-01-01T00:02:00.000Z",
              "generated_at": "2027-01-01T00:02:27.418Z",
              "predicted_spike_at": "2027-01-01T00:03:00.000Z",
              "confidence": "high",
              "method": "rhythm",
              "current_baseline": 4.6,
              "reason": null
            }
            """;

    private ForecastFixtures() {}

    public static String rhythm(String tenant, String endpoint, Instant observed, Instant generated, Instant spike) {
        var millis = new DateTimeFormatterBuilder().appendInstant(3).toFormatter();
        return """
                {"schema_version":3,"tenant_id":"%s","endpoint":"%s","latest_observed_at":"%s",
                 "generated_at":"%s","predicted_spike_at":"%s","confidence":"high",
                 "method":"rhythm","current_baseline":4.6,"reason":null}
                """.formatted(tenant, endpoint, millis.format(observed), millis.format(generated), millis.format(spike));
    }
}
