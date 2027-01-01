package com.velocache.middleware;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.velocache.middleware.service.TelemetryKey;
import com.velocache.middleware.entity.TrafficLog;
import com.velocache.middleware.repository.TrafficLogRepository;
import com.velocache.middleware.security.JwtUtil;
import com.velocache.middleware.service.CacheKeyBuilder;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.MOCK)
@AutoConfigureMockMvc
public class TenantIsolationIntegrationTest extends TestcontainersIntegrationSupport {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private JwtUtil jwtUtil;

    @Autowired
    private StringRedisTemplate stringRedisTemplate;

    @Autowired
    private RedisTemplate<String, Object> redisTemplate;

    @Autowired
    private TrafficLogRepository trafficLogRepository;

    private final ObjectMapper objectMapper = new ObjectMapper();

    @Autowired
    private CacheKeyBuilder cacheKeyBuilder;

    private String tenantA;
    private String tenantB;
    private String tokenA;
    private String tokenB;
    private final Set<String> logEndpoints = new HashSet<>();
    private final Set<String> logTenants = new HashSet<>();
    private final Set<String> redisKeys = new HashSet<>();

    @BeforeEach
    void setUp() {
        tenantA = "iso-a-" + UUID.randomUUID();
        tenantB = "iso-b-" + UUID.randomUUID();
        tokenA = jwtUtil.generateToken("test-user", tenantA, List.of("USER"));
        tokenB = jwtUtil.generateToken("test-user", tenantB, List.of("USER"));
        logEndpoints.clear();
        logTenants.clear();
        logTenants.add(tenantA);
        logTenants.add(tenantB);
        redisKeys.clear();
    }

    @AfterEach
    void cleanUp() {
        RuntimeException cleanupFailure = null;

        try {
            if (!redisKeys.isEmpty()) {
                redisTemplate.delete(redisKeys);
            }
        } catch (RuntimeException exception) {
            cleanupFailure = appendCleanupFailure(cleanupFailure, exception);
        }

        for (String tenantId : logTenants) {
            try {
                for (String endpoint : logEndpoints) {
                    List<TrafficLog> rows = trafficLogRepository.findByTenantIdAndEndpoint(tenantId, endpoint);
                    trafficLogRepository.deleteAll(rows);
                }
            } catch (RuntimeException exception) {
                cleanupFailure = appendCleanupFailure(cleanupFailure, exception);
            }
        }

        if (cleanupFailure != null) {
            throw new IllegalStateException("Failed to clean up one or more tenant test resources", cleanupFailure);
        }
    }

    private RuntimeException appendCleanupFailure(RuntimeException firstFailure, RuntimeException nextFailure) {
        if (firstFailure == null) {
            return nextFailure;
        }
        firstFailure.addSuppressed(nextFailure);
        return firstFailure;
    }

    private void trackTrafficKey(String tenantId, String requestUri) {
        redisKeys.add(TelemetryKey.encode(tenantId, requestUri));
    }

    private void trackCacheKey(String tenantId, String endpoint) {
        redisKeys.add(cacheKeyBuilder.build(tenantId, endpoint));
    }

    private void recordTraffic(String tenantId, String token, String endpoint, int requestCount) throws Exception {
        logTenants.add(tenantId);
        logEndpoints.add(endpoint);
        trackTrafficKey(tenantId, "/api/track");
        TrafficData data = new TrafficData();
        data.setEndpoint(endpoint);
        data.setRequestCount(requestCount);
        mockMvc.perform(post("/api/track")
                        .header("Authorization", "Bearer " + token)
                        .contentType("application/json")
                        .content(objectMapper.writeValueAsString(data)))
                .andExpect(result -> assertEquals(200, result.getResponse().getStatus()));
    }

    private JsonNode readHistory(String tenantId, String token, String endpoint) throws Exception {
        trackTrafficKey(tenantId, "/api/stats/" + endpoint);
        MvcResult result = mockMvc.perform(get("/api/stats/" + endpoint)
                        .header("Authorization", "Bearer " + token))
                .andReturn();
        assertEquals(200, result.getResponse().getStatus());
        return objectMapper.readTree(result.getResponse().getContentAsString());
    }

    private void assertSingleHistoryRecord(JsonNode records, String tenantId, String endpoint, int requestCount) {
        assertTrue(records.isArray());
        assertEquals(1, records.size());
        JsonNode record = records.get(0);
        assertEquals(tenantId, record.path("tenantId").asText());
        assertEquals(endpoint, record.path("endpoint").asText());
        assertEquals(requestCount, record.path("requestCount").asInt());
    }

    private String readCache(String tenantId, String token, String endpoint) throws Exception {
        trackTrafficKey(tenantId, "/api/data");
        trackCacheKey(tenantId, endpoint);
        MvcResult result = mockMvc.perform(get("/api/data")
                        .param("endpoint", endpoint)
                        .header("Authorization", "Bearer " + token))
                .andReturn();
        assertEquals(200, result.getResponse().getStatus());
        return result.getResponse().getContentAsString();
    }

    @Test
    void missingTokenIsRejected() throws Exception {
        mockMvc.perform(get("/api/data").param("endpoint", "/x"))
                .andExpect(result -> assertEquals(401, result.getResponse().getStatus()));

        mockMvc.perform(get("/api/data")
                        .param("endpoint", "/x")
                        .header("Authorization", "Bearer not-a-real-token"))
                .andExpect(result -> assertEquals(401, result.getResponse().getStatus()));
    }

    @Test
    void tenantCannotReadAnotherTenantsCache() throws Exception {
        String keyA = cacheKeyBuilder.build(tenantA, "/x");
        redisKeys.add(keyA);
        redisKeys.add(cacheKeyBuilder.build(tenantB, "/x"));
        trackTrafficKey(tenantA, "/api/data");
        trackTrafficKey(tenantB, "/api/data");
        stringRedisTemplate.opsForValue().set(keyA, "SECRET-A");

        MvcResult resultA = mockMvc.perform(get("/api/data")
                        .param("endpoint", "/x")
                        .header("Authorization", "Bearer " + tokenA))
                .andReturn();
        assertEquals(200, resultA.getResponse().getStatus());
        assertTrue(resultA.getResponse().getContentAsString().contains("SECRET-A"));

        MvcResult resultB = mockMvc.perform(get("/api/data")
                        .param("endpoint", "/x")
                        .header("Authorization", "Bearer " + tokenB))
                .andReturn();
        assertEquals(200, resultB.getResponse().getStatus());
        assertFalse(resultB.getResponse().getContentAsString().contains("SECRET-A"));
    }

    @Test
    void tenantCannotReadAnotherTenantsHistory() throws Exception {
        String endpoint = "iso-" + UUID.randomUUID();
        logEndpoints.add(endpoint);
        trackTrafficKey(tenantA, "/api/track");
        trackTrafficKey(tenantA, "/api/stats/" + endpoint);
        trackTrafficKey(tenantB, "/api/stats/" + endpoint);

        mockMvc.perform(post("/api/track")
                        .header("Authorization", "Bearer " + tokenA)
                        .contentType("application/json")
                        .content("{\"endpoint\":\"" + endpoint + "\",\"requestCount\":7}"))
                .andExpect(result -> assertEquals(200, result.getResponse().getStatus()));

        MvcResult resultA = mockMvc.perform(get("/api/stats/" + endpoint)
                        .header("Authorization", "Bearer " + tokenA))
                .andReturn();
        assertEquals(200, resultA.getResponse().getStatus());
        assertTrue(resultA.getResponse().getContentAsString().contains(tenantA));

        MvcResult resultB = mockMvc.perform(get("/api/stats/" + endpoint)
                        .header("Authorization", "Bearer " + tokenB))
                .andReturn();
        assertEquals(200, resultB.getResponse().getStatus());
        assertEquals("[]", resultB.getResponse().getContentAsString());
    }

    @Test
    void rateLimitIsPerTenant() throws Exception {
        trackTrafficKey(tenantA, "/api/stats/iso-limit");
        trackTrafficKey(tenantB, "/api/stats/iso-limit");
        int allowed = 0;
        int rejected = 0;

        for (int i = 0; i < 105; i++) {
            int status = mockMvc.perform(get("/api/stats/iso-limit")
                            .header("Authorization", "Bearer " + tokenA))
                    .andReturn()
                    .getResponse()
                    .getStatus();
            if (status == 200) {
                allowed++;
            } else if (status == 429) {
                rejected++;
            }
        }

        assertEquals(100, allowed);
        assertEquals(5, rejected);
        assertEquals(105L, redisTemplate.opsForZSet().zCard(TelemetryKey.encode(tenantA, "/api/stats/iso-limit")));

        mockMvc.perform(get("/api/stats/iso-limit")
                        .header("Authorization", "Bearer " + tokenB))
                .andExpect(result -> assertEquals(200, result.getResponse().getStatus()));
    }

    @Test
    void caseDistinctTenantsRemainIsolatedInHistory() throws Exception {
        String lowerTenant = "case-tenant-" + UUID.randomUUID().toString().toLowerCase(Locale.ROOT);
        String upperTenant = lowerTenant.toUpperCase(Locale.ROOT);
        String lowerToken = jwtUtil.generateToken("test-user", lowerTenant, List.of("USER"));
        String upperToken = jwtUtil.generateToken("test-user", upperTenant, List.of("USER"));
        String endpoint = "case-history-" + UUID.randomUUID();

        recordTraffic(lowerTenant, lowerToken, endpoint, 17);
        recordTraffic(upperTenant, upperToken, endpoint, 29);

        assertSingleHistoryRecord(readHistory(lowerTenant, lowerToken, endpoint), lowerTenant, endpoint, 17);
        assertSingleHistoryRecord(readHistory(upperTenant, upperToken, endpoint), upperTenant, endpoint, 29);
    }

    @Test
    void caseDistinctEndpointsRemainIsolatedInHistory() throws Exception {
        String endpointLower = ("case-endpoint-" + UUID.randomUUID()).toLowerCase(Locale.ROOT);
        String endpointUpper = endpointLower.toUpperCase(Locale.ROOT);

        recordTraffic(tenantA, tokenA, endpointLower, 31);
        recordTraffic(tenantA, tokenA, endpointUpper, 47);

        assertSingleHistoryRecord(readHistory(tenantA, tokenA, endpointLower), tenantA, endpointLower, 31);
        assertSingleHistoryRecord(readHistory(tenantA, tokenA, endpointUpper), tenantA, endpointUpper, 47);
    }

    @Test
    void caseDistinctTenantsRemainIsolatedInRedisCache() throws Exception {
        String lowerTenant = "case-cache-" + UUID.randomUUID().toString().toLowerCase(Locale.ROOT);
        String upperTenant = lowerTenant.toUpperCase(Locale.ROOT);
        String lowerToken = jwtUtil.generateToken("test-user", lowerTenant, List.of("USER"));
        String upperToken = jwtUtil.generateToken("test-user", upperTenant, List.of("USER"));
        String endpoint = "cache-endpoint-" + UUID.randomUUID();
        String lowerKey = cacheKeyBuilder.build(lowerTenant, endpoint);
        String upperKey = cacheKeyBuilder.build(upperTenant, endpoint);
        String lowerValue = "origin-data-for-" + lowerTenant + endpoint;
        String upperValue = "origin-data-for-" + upperTenant + endpoint;

        assertFalse(lowerKey.equals(upperKey));
        assertEquals(lowerValue, readCache(lowerTenant, lowerToken, endpoint));
        assertEquals(upperValue, readCache(upperTenant, upperToken, endpoint));
        assertEquals(lowerValue, stringRedisTemplate.opsForValue().get(lowerKey));
        assertEquals(upperValue, stringRedisTemplate.opsForValue().get(upperKey));
    }

    @Test
    void caseDistinctEndpointsRemainIsolatedInRedisCache() throws Exception {
        String endpointLower = ("cache-endpoint-" + UUID.randomUUID()).toLowerCase(Locale.ROOT);
        String endpointUpper = endpointLower.toUpperCase(Locale.ROOT);
        String lowerKey = cacheKeyBuilder.build(tenantA, endpointLower);
        String upperKey = cacheKeyBuilder.build(tenantA, endpointUpper);
        String lowerValue = "origin-data-for-" + tenantA + endpointLower;
        String upperValue = "origin-data-for-" + tenantA + endpointUpper;
        String trafficKey = TelemetryKey.encode(tenantA, "/api/data");

        assertFalse(lowerKey.equals(upperKey));
        assertEquals(lowerValue, readCache(tenantA, tokenA, endpointLower));
        assertEquals(upperValue, readCache(tenantA, tokenA, endpointUpper));
        assertEquals(lowerValue, stringRedisTemplate.opsForValue().get(lowerKey));
        assertEquals(upperValue, stringRedisTemplate.opsForValue().get(upperKey));
        assertEquals(2L, redisTemplate.opsForZSet().zCard(trafficKey));
    }
}
