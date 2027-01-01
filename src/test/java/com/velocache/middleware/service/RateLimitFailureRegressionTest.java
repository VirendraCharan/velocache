package com.velocache.middleware.service;

import com.velocache.middleware.config.RateLimitProperties;
import com.velocache.middleware.controller.DashboardController;
import com.velocache.middleware.controller.PublicDemoController;
import com.velocache.middleware.interceptor.OpsKeyInterceptor;
import com.velocache.middleware.interceptor.RateLimitInterceptor;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.dao.InvalidDataAccessApiUsageException;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.RedisSystemException;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.time.Clock;
import java.time.Duration;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SuppressWarnings("unchecked")
class RateLimitFailureRegressionTest {
    private final RedisTemplate<String, Object> redis = mock();
    private RateLimitInterceptor interceptor;

    @BeforeEach
    void setUp() {
        var properties = new RateLimitProperties(100, Duration.ofMillis(60_001), null);
        interceptor = new RateLimitInterceptor(new RedisSlidingWindowService(redis, properties), properties);
    }

    @Test
    void nullScriptResultAllowsAuthenticatedRequest() throws Exception {
        assertAuthenticatedRequestAllowed();
        assertPublicMutationsBlocked();
    }

    @Test
    void unexpectedScriptResultAllowsAuthenticatedRequest() throws Exception {
        when(redis.execute(any(RedisScript.class), anyList(), any(Object[].class))).thenReturn(2L);
        assertAuthenticatedRequestAllowed();
        assertPublicMutationsBlocked();
    }

    static List<RuntimeException> redisFailures() {
        return List.of(new RedisConnectionFailureException("fixture"), new QueryTimeoutException("fixture"),
                new RedisSystemException("fixture", new Exception()));
    }

    @ParameterizedTest
    @MethodSource("redisFailures")
    void unavailableRedisBlocksBothPublicMutations(RuntimeException failure) throws Exception {
        when(redis.execute(any(RedisScript.class), anyList(), any(Object[].class))).thenThrow(failure);
        assertAuthenticatedRequestAllowed();
        assertPublicMutationsBlocked();
    }

    private void assertPublicMutationsBlocked() throws Exception {
        var controller = new PublicDemoController();
        DemoSimulationService simulation = mock();
        DemoOutageService outage = mock();
        ReflectionTestUtils.setField(controller, "demoSimulationService", simulation);
        ReflectionTestUtils.setField(controller, "demoOutageService", outage);
        ReflectionTestUtils.setField(controller, "demoTenantsCsv", "demo-a");
        ReflectionTestUtils.setField(controller, "demoRhythmTenant", "demo-rhythm");
        var mvc = MockMvcBuilders.standaloneSetup(controller).addInterceptors(interceptor).build();
        mvc.perform(post("/api/public/simulate").param("tenantId", "demo-a")).andExpect(status().isServiceUnavailable());
        mvc.perform(post("/api/public/kill-redis").param("tenantId", "demo-a")).andExpect(status().isServiceUnavailable());
        verifyNoInteractions(simulation, outage);
    }

    @Test
    void exhaustionReturnsCompatibleJsonAndRoundedRetryHeader() throws Exception {
        when(redis.execute(any(RedisScript.class), anyList(), any(Object[].class))).thenReturn(0L);
        var request = new MockHttpServletRequest("GET", "/api/data");
        var response = new MockHttpServletResponse();
        assertFalse(interceptor.preHandle(request, response, new Object()));
        assertEquals(429, response.getStatus());
        assertEquals("61", response.getHeader("Retry-After"));
        assertEquals("{\"error\":\"Rate limit exceeded\",\"retryAfterSeconds\":61}", response.getContentAsString());
    }

    @Test
    void queryVariationsUseTheSameTenantQuotaKey() throws Exception {
        var key = List.of("velocache:ratelimit-v2:tenant:74656e616e74:2f6170692f64617461");
        when(redis.execute(any(RedisScript.class), org.mockito.ArgumentMatchers.eq(key), any(Object[].class)))
                .thenReturn(1L, 0L);
        var firstRequest = new MockHttpServletRequest("GET", "/api/data");
        firstRequest.setAttribute("tenantId", "tenant");
        firstRequest.setQueryString("endpoint=/a");
        var secondRequest = new MockHttpServletRequest("GET", "/api/data");
        secondRequest.setAttribute("tenantId", "tenant");
        secondRequest.setQueryString("endpoint=/b");
        assertTrue(interceptor.preHandle(firstRequest, new MockHttpServletResponse(), new Object()));
        var response = new MockHttpServletResponse();
        assertFalse(interceptor.preHandle(secondRequest, response, new Object()));
        assertEquals(429, response.getStatus());
        verify(redis, times(2)).execute(any(RedisScript.class), org.mockito.ArgumentMatchers.eq(key), any(Object[].class));
    }

    @ParameterizedTest
    @MethodSource("redisFailures")
    void unavailableAdmissionStillRunsDashboardAuthorizationAndOnlyTelemetryReadsReturn503(
            RuntimeException failure) throws Exception {
        TenantTrafficService traffic = mock();
        when(traffic.getCountsByEpochMinute("demo-a", "/api/data")).thenThrow(failure);
        var dashboard = new DashboardService();
        ReflectionTestUtils.setField(dashboard, "tenantTrafficService", traffic);
        ReflectionTestUtils.setField(dashboard, "clock", Clock.systemUTC());
        var privateController = new DashboardController();
        ReflectionTestUtils.setField(privateController, "dashboardService", dashboard);
        var publicController = new PublicDemoController();
        ReflectionTestUtils.setField(publicController, "dashboardService", dashboard);
        ReflectionTestUtils.setField(publicController, "demoTenantsCsv", "demo-a");
        var ops = new OpsKeyInterceptor();
        ReflectionTestUtils.setField(ops, "opsKey", "test-ops");
        var mvc = MockMvcBuilders.standaloneSetup(privateController, publicController)
                .addInterceptors(interceptor).addMappedInterceptors(new String[]{"/api/dashboard/**"}, ops).build();

        mvc.perform(get("/api/dashboard/traffic-series").param("tenantId", "demo-a").param("endpoint", "/api/data"))
                .andExpect(status().isUnauthorized());
        verifyNoInteractions(traffic);
        for (String path : List.of("traffic-series", "forecast-overlay")) {
            mvc.perform(get("/api/dashboard/" + path).header("X-Ops-Key", "test-ops")
                            .param("tenantId", "demo-a").param("endpoint", "/api/data"))
                    .andExpect(status().isServiceUnavailable());
        }
        mvc.perform(get("/api/public/forecast-overlay").param("tenantId", "demo-a"))
                .andExpect(status().isServiceUnavailable());
        mvc.perform(get("/api/public/tenants")).andExpect(status().isOk());
    }

    static List<RuntimeException> programmingErrors() {
        return List.of(new IllegalStateException("fixture"), new InvalidDataAccessApiUsageException("fixture"));
    }

    @ParameterizedTest
    @MethodSource("programmingErrors")
    void unrelatedReadExceptionStillPropagates(RuntimeException problem) {
        TenantTrafficService traffic = mock();
        when(traffic.getCountsByEpochMinute("tenant", "/api/data")).thenThrow(problem);
        var dashboard = new DashboardService();
        ReflectionTestUtils.setField(dashboard, "tenantTrafficService", traffic);
        ReflectionTestUtils.setField(dashboard, "clock", Clock.systemUTC());
        assertSame(problem, assertThrows(RuntimeException.class,
                () -> dashboard.getTrafficSeries("tenant", "/api/data", 15)));
    }

    private void assertAuthenticatedRequestAllowed() throws Exception {
        var request = new MockHttpServletRequest("GET", "/api/data");
        request.setAttribute("tenantId", "tenant");
        assertTrue(interceptor.preHandle(request, new MockHttpServletResponse(), new Object()));
    }
}
