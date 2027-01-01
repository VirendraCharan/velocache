package com.velocache.middleware.service;

import com.velocache.middleware.config.RateLimitProperties;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.context.properties.ConfigurationPropertiesBindException;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.core.env.MapPropertySource;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class RateLimitBindingTest {
    private static final String PREFIX = "velocache.rate-limit.";

    @Test
    void defaultsAreAvailableWithoutConfiguration() {
        try (var context = context(Map.of())) {
            context.refresh();
            var properties = context.getBean(RateLimitProperties.class);
            assertEquals(100, properties.defaultLimit());
            assertEquals(100, properties.limitForTenant("unknown"));
            assertEquals(60_000, properties.windowMillis());
        }
    }

    @Test
    void bindsExactTenantValuesAndSharedWindow() {
        try (var context = context(Map.of(
                PREFIX + "default-limit", "20", PREFIX + "window", "1501ms",
                PREFIX + "tenant-overrides[0].tenant", "A:東é", PREFIX + "tenant-overrides[0].limit", "3",
                PREFIX + "tenant-overrides[1].tenant", "a:東é", PREFIX + "tenant-overrides[1].limit", "5"))) {
            context.refresh();
            var properties = context.getBean(RateLimitProperties.class);
            assertEquals(3, properties.limitForTenant("A:東é"));
            assertEquals(5, properties.limitForTenant("a:東é"));
            assertEquals(20, properties.limitForTenant("A:東e\u0301"));
            assertEquals(1501, properties.windowMillis());
            assertEquals(2, properties.retryAfterSeconds());
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"default-limit=0", "default-limit=-1", "window=0ms", "window=-2s",
            "window=PT0.0001S", "window=PT0.0011S", "window=4503599627370496ms", "window=PT9223372036854775807S",
            "tenant-overrides[0].limit=0", "tenant-overrides[0].limit=-1", "tenant-overrides[0].tenant=  "})
    void refusesInvalidValuesAtStartup(String setting) {
        String[] pair = setting.split("=", 2);
        var values = new java.util.HashMap<String, Object>(Map.of(
                PREFIX + "tenant-overrides[0].tenant", "valid", PREFIX + "tenant-overrides[0].limit", "1"));
        values.put(PREFIX + pair[0], pair[1]);
        assertInvalid(values);
    }

    @Test
    void duplicateExactTenantsFailAtStartup() {
        assertInvalid(Map.of(PREFIX + "tenant-overrides[0].tenant", "A:東",
                PREFIX + "tenant-overrides[0].limit", "1", PREFIX + "tenant-overrides[1].tenant", "A:東",
                PREFIX + "tenant-overrides[1].limit", "2"));
    }

    private void assertInvalid(Map<String, Object> properties) {
        try (var context = context(properties)) {
            assertThrows(ConfigurationPropertiesBindException.class, context::refresh);
        }
    }

    private AnnotationConfigApplicationContext context(Map<String, Object> properties) {
        var context = new AnnotationConfigApplicationContext();
        context.getEnvironment().getPropertySources().addFirst(new MapPropertySource("test-policy", properties));
        context.register(BindingConfiguration.class);
        return context;
    }

    @EnableConfigurationProperties(RateLimitProperties.class)
    static class BindingConfiguration {}
}
