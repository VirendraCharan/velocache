package com.velocache.middleware;

import com.velocache.middleware.controller.BenchmarkMetricsController;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.ApplicationContext;
import org.springframework.test.web.servlet.MockMvc;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(properties = {"velocache.ops-key=mock-mvc-only", "velocache.demo-rhythm.enabled=false"})
@AutoConfigureMockMvc
class DisabledBenchmarkMetricsIntegrationTest extends TestcontainersIntegrationSupport {
    @Test
    void endpointIsAbsentByDefault(@Autowired ApplicationContext context, @Autowired MockMvc mvc) throws Exception {
        assertTrue(context.getBeansOfType(BenchmarkMetricsController.class).isEmpty());
        mvc.perform(get("/api/dashboard/benchmark-metrics").header("X-Ops-Key", "mock-mvc-only")
                .param("tenantId", "bench-a")).andExpect(status().isNotFound());
    }
}
