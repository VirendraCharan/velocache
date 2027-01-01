package com.velocache.middleware;

import com.velocache.middleware.security.JwtUtil;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.test.web.servlet.MockMvc;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest(properties = {
        "velocache.benchmark.enabled=true", "velocache.benchmark.tenants=bench-a,bench-b",
        "velocache.ops-key=mock-mvc-only", "velocache.demo-rhythm.enabled=false", "velocache.warming.enabled=false"
})
@AutoConfigureMockMvc
class BenchmarkMetricsIntegrationTest extends TestcontainersIntegrationSupport {
    private static final String URL = "/api/dashboard/benchmark-metrics";
    private static final String KEY = "mock-mvc-only";
    @Autowired MockMvc mvc;
    @Autowired JwtUtil jwt;

    @Test
    void missingAndWrongKeysFailEvenWithValidTenantJwt() throws Exception {
        var token = jwt.generateToken("user", "bench-a", List.of("USER"));
        mvc.perform(get(URL).param("tenantId", "bench-a")).andExpect(status().isUnauthorized());
        mvc.perform(get(URL).param("tenantId", "bench-a").header("Authorization", "Bearer " + token)
                .header("X-Ops-Key", "wrong")).andExpect(status().isUnauthorized());
    }

    @Test
    void dashboardCountersRequireOpsKeyAndPublicCountersRequireDemoTenant() throws Exception {
        var token = jwt.generateToken("user", "bench-b", List.of("USER"));
        mvc.perform(get("/api/dashboard/cache-stats").param("tenantId", "bench-b")
                        .header("Authorization", "Bearer " + token)).andExpect(status().isUnauthorized());
        mvc.perform(get("/api/dashboard/cache-stats").param("tenantId", "bench-b")
                        .header("X-Ops-Key", KEY)).andExpect(status().isOk())
                .andExpect(jsonPath("$.tenantId").value("bench-b"));
        mvc.perform(get("/api/public/cache-stats").param("tenantId", "bench-b"))
                .andExpect(status().isNotFound());
    }

    @Test
    void missingAndUnlistedTenantsCannotBeQueried() throws Exception {
        mvc.perform(get(URL).header("X-Ops-Key", KEY)).andExpect(status().isBadRequest());
        for (String id : List.of("", " ", "Bench-a", "unknown", "*", "bench-a,bench-b")) {
            mvc.perform(get(URL).header("X-Ops-Key", KEY).param("tenantId", id))
                    .andExpect(status().isNotFound()).andExpect(content().string(""));
        }
        mvc.perform(get("/api/public/benchmark-metrics").param("tenantId", "bench-a"))
                .andExpect(status().isNotFound());
    }

    @Test
    void authorizedSnapshotReflectsActualDataPathAndIsolatesTenants() throws Exception {
        var token = jwt.generateToken("user", "bench-a", List.of("USER"));
        mvc.perform(get("/api/data").param("endpoint", "/api/data").header("Authorization", "Bearer " + token)
                        .header("X-Ops-Key", KEY).header("X-Benchmark-Cache", "bypass"))
                .andExpect(status().isOk()).andExpect(content().string("origin-data-for-bench-a/api/data"));

        var result = mvc.perform(get(URL).header("X-Ops-Key", KEY).param("tenantId", "bench-a"))
                .andExpect(status().isOk()).andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$.schemaVersion").value(1))
                .andExpect(jsonPath("$.tenantId").value("bench-a"))
                .andExpect(jsonPath("$.warmingEnabled").value(false))
                .andExpect(jsonPath("$.cache.hits").value(0))
                .andExpect(jsonPath("$.cache.misses").value(1))
                .andExpect(jsonPath("$.origin.REQUEST_BYPASS.attempts").value(1))
                .andExpect(jsonPath("$.origin.REQUEST_BYPASS.successes").value(1))
                .andExpect(jsonPath("$.origin.REQUEST_BYPASS.failures").value(0))
                .andExpect(jsonPath("$.origin.REQUEST_BYPASS.inFlight").value(0))
                .andExpect(jsonPath("$.origin.REQUEST_CACHE_ASIDE.attempts").value(0))
                .andExpect(jsonPath("$.origin.REQUEST_OUTAGE.attempts").value(0))
                .andExpect(jsonPath("$.origin.PREDICTIVE.attempts").value(0))
                .andExpect(jsonPath("$.warming.writeSuccesses").value(0))
                .andExpect(jsonPath("$.warming.attempts").value(0))
                .andExpect(jsonPath("$.warming.failures").value(0))
                .andExpect(jsonPath("$.warming.inFlight").value(0))
                .andReturn().getResponse().getContentAsString();
        assertFalse(result.contains(KEY));
        assertFalse(result.contains(token));
        var tree = new tools.jackson.databind.ObjectMapper().readTree(result);
        Instant.parse(tree.get("capturedAtUtc").asString());
        var id = UUID.fromString(tree.get("processId").asString());
        mvc.perform(get(URL).header("X-Ops-Key", KEY).param("tenantId", "bench-b"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.processId").value(id.toString()))
                .andExpect(jsonPath("$.tenantId").value("bench-b"))
                .andExpect(jsonPath("$.cache.misses").value(0))
                .andExpect(jsonPath("$.origin.REQUEST_BYPASS.attempts").value(0));
    }
}
