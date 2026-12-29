package com.velocache.middleware.service;

import com.velocache.middleware.dto.ForecastData;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

public record ForecastFileIdentity(String tenant, String endpoint) {
    public ForecastFileIdentity {
        if (tenant == null || tenant.isBlank() || endpoint == null || endpoint.isEmpty()
                || !StandardCharsets.UTF_8.newEncoder().canEncode(tenant)
                || !StandardCharsets.UTF_8.newEncoder().canEncode(endpoint)) {
            throw new IllegalArgumentException("Invalid forecast identity");
        }
    }

    public String digest() {
        try {
            MessageDigest hash = MessageDigest.getInstance("SHA-256");
            update(hash, tenant);
            update(hash, endpoint);
            return HexFormat.of().formatHex(hash.digest());
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static void update(MessageDigest hash, String value) {
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        hash.update(ByteBuffer.allocate(4).putInt(bytes.length).array());
        hash.update(bytes);
    }

    public String forecastName() {
        return digest() + "-forecast.json";
    }

    public static ForecastFileIdentity from(ForecastData forecast) {
        return new ForecastFileIdentity(forecast.getTenantId(), forecast.getEndpoint());
    }
}
