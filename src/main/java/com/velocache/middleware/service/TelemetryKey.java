package com.velocache.middleware.service;

import java.nio.charset.StandardCharsets;
import java.util.HexFormat;

public final class TelemetryKey {
    private static final String PREFIX = "velocache:traffic-v2:";
    public static final String PATTERN = PREFIX + "*";

    private TelemetryKey() {}

    public static String encode(String tenant, String endpoint) {
        ForecastFileIdentity identity = new ForecastFileIdentity(tenant, endpoint);
        return PREFIX + hex(identity.tenant()) + ":" + hex(identity.endpoint());
    }

    private static String hex(String value) {
        return HexFormat.of().formatHex(value.getBytes(StandardCharsets.UTF_8));
    }

    public static ForecastFileIdentity parse(String key) {
        if (!key.startsWith(PREFIX)) {
            throw new IllegalArgumentException("Wrong telemetry namespace");
        }
        String[] parts = key.substring(PREFIX.length()).split(":", -1);
        if (parts.length != 2) {
            throw new IllegalArgumentException("Invalid telemetry key");
        }
        String tenant = new String(HexFormat.of().parseHex(parts[0]), StandardCharsets.UTF_8);
        String endpoint = new String(HexFormat.of().parseHex(parts[1]), StandardCharsets.UTF_8);
        // Round-trip rejects noncanonical hex and invalid UTF-8 replacement.
        if (!encode(tenant, endpoint).equals(key)) {
            throw new IllegalArgumentException("Noncanonical telemetry key");
        }
        return new ForecastFileIdentity(tenant, endpoint);
    }
}
