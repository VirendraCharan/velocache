package com.velocache.packaging;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import org.springframework.test.web.servlet.MockMvc;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(classes = PackagedSecurityConfigurationTest.WebApplication.class, properties = {
        "spring.config.location=classpath:application.properties.example[.properties]",
        "management.health.redis.enabled=false",
        "spring.autoconfigure.exclude=org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration"
})
@AutoConfigureMockMvc
class PackagedSecurityConfigurationTest {
    @Configuration(proxyBeanMethods = false)
    @EnableAutoConfiguration
    static class WebApplication {}

    @Autowired Environment environment;
    @Autowired MockMvc mvc;

    @Test
    void imagePropertiesContainNoActiveExampleCredentials() {
        assertFalse(environment.containsProperty("velocache.ops-key"));
        assertFalse(environment.containsProperty("velocache.dev-token-secret"));
    }

    @Test
    void onlyHealthIsMapped() throws Exception {
        mvc.perform(get("/actuator/health")).andExpect(status().isOk());
        mvc.perform(get("/actuator/metrics")).andExpect(status().isNotFound());
        mvc.perform(get("/actuator/metrics/jvm.memory.used")).andExpect(status().isNotFound());
    }
}
