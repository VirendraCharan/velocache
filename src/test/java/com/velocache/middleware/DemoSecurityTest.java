package com.velocache.middleware;

import com.velocache.middleware.controller.DashboardController;
import com.velocache.middleware.controller.DevTokenController;
import com.velocache.middleware.controller.PublicDemoController;
import com.velocache.middleware.interceptor.OpsKeyInterceptor;
import com.velocache.middleware.security.JwtUtil;
import com.velocache.middleware.service.DashboardService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.BeanCreationException;
import org.springframework.boot.test.util.TestPropertyValues;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import tools.jackson.databind.ObjectMapper;

import java.time.Clock;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class DemoSecurityTest {
    private static final String DEV = "fixture-dev-credential";

    @ParameterizedTest
    @ValueSource(strings = {"default", "local", "test", "prod", "production"})
    void nonDevProfilesDoNotRegisterTheDevIssuer(String profile) {
        try (var context = devContext(profile)) {
            context.refresh();
            assertTrue(context.getBeansOfType(DevTokenController.class).isEmpty());
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"prod", "production", "PROD"})
    void productionCannotBeCombinedWithDevIssuance(String production) {
        try (var context = devContext("dev", production)) {
            TestPropertyValues.of("velocache.dev-token-secret=" + DEV).applyTo(context);
            assertThrows(BeanCreationException.class, context::refresh);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"", " \u2003"})
    void devProfileRequiresExplicitNonblankCredential(String secret) {
        try (var context = devContext("dev")) {
            TestPropertyValues.of("velocache.dev-token-secret=" + secret).applyTo(context);
            assertThrows(BeanCreationException.class, context::refresh);
        }
    }

    @Test
    void devProfileRejectsMissingCredentialAtStartup() {
        try (var context = devContext("dev")) {
            assertThrows(BeanCreationException.class, context::refresh);
        }
    }

    @Test
    void devTokenResponseKeepsTheSimulatorWireContract() throws Exception {
        try (var context = devContext("dev")) {
            TestPropertyValues.of("velocache.dev-token-secret=" + DEV).applyTo(context);
            context.refresh();
            var mvc = MockMvcBuilders.standaloneSetup(context.getBean(DevTokenController.class)).build();
            mvc.perform(post("/api/dev/token").param("tenantId", "test-a"))
                    .andExpect(status().isForbidden());
            mvc.perform(post("/api/dev/token").param("tenantId", "test-a").header("X-Dev-Secret", "wrong"))
                    .andExpect(status().isForbidden());
            mvc.perform(post("/api/dev/token").param("tenantId", " ").header("X-Dev-Secret", DEV))
                    .andExpect(status().isBadRequest()).andExpect(header().string("Cache-Control", "no-store"));
            String tenant = "Team:雪";
            String token = mvc.perform(post("/api/dev/token").param("tenantId", tenant).header("X-Dev-Secret", DEV))
                    .andExpect(status().isOk()).andExpect(header().string("Cache-Control", "no-store"))
                    .andReturn().getResponse().getContentAsString();
            var claims = context.getBean(JwtUtil.class).validateAndParse(token);
            assertEquals(tenant, claims.tenantId());
            assertTrue(claims.hasUserPermission());
        }
    }

    @Test
    void publicPublicationIsOptInWhileStaffUsesTheOpsKey() throws Exception {
        var dashboardService = mock(DashboardService.class);
        when(dashboardService.getBenchmark()).thenReturn(new ObjectMapper().readTree("{\"reviewed\":true}"));
        var publicDemo = new PublicDemoController();
        ReflectionTestUtils.setField(publicDemo, "dashboardService", dashboardService);
        var dashboard = new DashboardController();
        ReflectionTestUtils.setField(dashboard, "dashboardService", dashboardService);
        var ops = new OpsKeyInterceptor();
        ReflectionTestUtils.setField(ops, "opsKey", "fixture-ops-key");
        var mvc = MockMvcBuilders.standaloneSetup(publicDemo, dashboard)
                .addMappedInterceptors(new String[]{"/api/dashboard/**"}, ops).build();

        mvc.perform(get("/api/public/benchmark")).andExpect(status().isNotFound());
        mvc.perform(get("/api/dashboard/benchmark")).andExpect(status().isUnauthorized());
        verifyNoInteractions(dashboardService);
        mvc.perform(get("/api/dashboard/benchmark").header("X-Ops-Key", "fixture-ops-key"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.reviewed").value(true));

        ReflectionTestUtils.setField(publicDemo, "publicBenchmarkEnabled", true);
        mvc.perform(get("/api/public/benchmark"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.reviewed").value(true));
        when(dashboardService.getBenchmark()).thenReturn(null);
        mvc.perform(get("/api/public/benchmark")).andExpect(status().isNotFound());
    }

    @Test
    void publicAllowListIsExactAndPinsTheForecastEndpoint() throws Exception {
        var dashboardService = mock(DashboardService.class);
        var controller = new PublicDemoController();
        ReflectionTestUtils.setField(controller, "dashboardService", dashboardService);
        ReflectionTestUtils.setField(controller, "demoTenantsCsv", "Demo:雪");
        ReflectionTestUtils.setField(controller, "demoRhythmTenant", "demo-rhythm");
        var mvc = MockMvcBuilders.standaloneSetup(controller).build();

        for (String path : new String[]{"cache-stats", "forecast-overlay", "status", "warming-events"}) {
            mvc.perform(get("/api/public/" + path).param("tenantId", "demo:雪")).andExpect(status().isNotFound());
        }
        for (String path : new String[]{"kill-redis", "simulate"}) {
            mvc.perform(post("/api/public/" + path).param("tenantId", "private-a")).andExpect(status().isNotFound());
        }
        verifyNoInteractions(dashboardService);
        mvc.perform(get("/api/public/forecast-overlay").param("tenantId", "Demo:雪")
                        .param("endpoint", "untrusted").param("minutes", "100"))
                .andExpect(status().isOk());
        verify(dashboardService).getOverlay("Demo:雪", "/api/data", 60);
    }

    private static AnnotationConfigApplicationContext devContext(String... profiles) {
        var context = new AnnotationConfigApplicationContext();
        context.setEnvironment(new MockEnvironment());
        context.getEnvironment().setActiveProfiles(profiles);
        context.registerBean(JwtUtil.class, () -> new JwtUtil(JwtRejectionRegressionTest.SECRET, false,
                "fixture-issuer", "fixture-audience", new MockEnvironment(), Clock.systemUTC()));
        context.register(DevTokenController.class);
        return context;
    }
}
