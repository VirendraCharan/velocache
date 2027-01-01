package com.velocache.middleware.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

@ConfigurationProperties("velocache.rate-limit")
public final class RateLimitProperties {
    // Keep the doubled TTL within Lua's exact integer range.
    private static final long MAX_WINDOW_MILLIS = ((1L << 53) - 1) / 2;

    private final int defaultLimit;
    private final long windowMillis;
    private final Map<String, Integer> tenantLimits;

    public RateLimitProperties(@DefaultValue("100") int defaultLimit,
                               @DefaultValue("60s") Duration window,
                               List<TenantOverride> tenantOverrides) {
        if (defaultLimit <= 0) {
            throw new IllegalArgumentException("rate-limit.default-limit must be positive");
        }
        long millis;
        try {
            millis = window.toMillis();
        } catch (ArithmeticException exception) {
            throw new IllegalArgumentException("rate-limit.window is too large", exception);
        }
        if (millis <= 0 || millis > MAX_WINDOW_MILLIS || !window.equals(Duration.ofMillis(millis))) {
            throw new IllegalArgumentException("rate-limit.window must be a positive whole number of milliseconds "
                    + "no greater than " + MAX_WINDOW_MILLIS);
        }
        Map<String, Integer> limits = new HashMap<>();
        if (tenantOverrides != null) {
            for (TenantOverride override : tenantOverrides) {
                if (limits.putIfAbsent(override.tenant(), override.limit()) != null) {
                    throw new IllegalArgumentException("rate-limit.tenant-overrides contains a duplicate tenant");
                }
            }
        }
        this.defaultLimit = defaultLimit;
        this.windowMillis = millis;
        this.tenantLimits = Map.copyOf(limits);
    }

    public int defaultLimit() {
        return defaultLimit;
    }

    public int limitForTenant(String tenant) {
        return tenantLimits.getOrDefault(tenant, defaultLimit);
    }

    public long windowMillis() {
        return windowMillis;
    }

    public long retryAfterSeconds() {
        return Math.ceilDiv(windowMillis, 1000);
    }

    public record TenantOverride(String tenant, int limit) {
        public TenantOverride {
            if (tenant == null || tenant.isBlank()) {
                throw new IllegalArgumentException("rate-limit.tenant-overrides requires a nonblank tenant");
            }
            if (limit <= 0) {
                throw new IllegalArgumentException("rate-limit.tenant-overrides requires a positive limit");
            }
        }
    }
}
