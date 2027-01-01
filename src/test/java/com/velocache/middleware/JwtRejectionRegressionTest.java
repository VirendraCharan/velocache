package com.velocache.middleware;

import com.velocache.middleware.interceptor.TrafficTrackingInterceptor;
import com.velocache.middleware.security.JwtUtil;
import com.velocache.middleware.service.TenantTrafficService;
import io.jsonwebtoken.JwtBuilder;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.test.util.ReflectionTestUtils;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.util.Date;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.verifyNoInteractions;

class JwtRejectionRegressionTest {
    static final String SECRET = "fixture-signing-key-used-only-in-tests";

    static JwtBuilder token() {
        return Jwts.builder().subject("fixture-user")
                .issuer("velocache").audience().add("velocache-api").and()
                .issuedAt(new Date()).claim("tenant_id", "fixture-tenant")
                .claim("roles", List.of("USER"))
                .signWith(Keys.hmacShaKeyFor(SECRET.getBytes(StandardCharsets.UTF_8)));
    }

    @Test
    void wrongTypeTenantReturns401BeforeTelemetry() throws Exception {
        assertRejected(token().expiration(new Date(System.currentTimeMillis() + 60_000))
                .claim("tenant_id", 17).compact());
    }

    @Test
    void missingExpirationReturns401BeforeTelemetry() throws Exception {
        assertRejected(token().compact());
    }

    @Test
    void unrelatedArgumentErrorsPropagate() {
        var jwt = mock(JwtUtil.class);
        var problem = new IllegalArgumentException("unrelated programming error");
        when(jwt.validateAndParse("fixture")).thenThrow(problem);
        var interceptor = new TrafficTrackingInterceptor();
        ReflectionTestUtils.setField(interceptor, "jwtUtil", jwt);
        var request = new MockHttpServletRequest("GET", "/api/data");
        request.addHeader("Authorization", "Bearer fixture");
        assertSame(problem, assertThrows(IllegalArgumentException.class,
                () -> interceptor.preHandle(request, new MockHttpServletResponse(), new Object())));
    }

    private void assertRejected(String token) throws Exception {
        var traffic = mock(TenantTrafficService.class);
        var interceptor = new TrafficTrackingInterceptor();
        ReflectionTestUtils.setField(interceptor, "trafficService", traffic);
        ReflectionTestUtils.setField(interceptor, "jwtUtil",
                new JwtUtil(SECRET, false, "velocache", "velocache-api", new MockEnvironment(), Clock.systemUTC()));
        var request = new MockHttpServletRequest("GET", "/api/data");
        request.addHeader("Authorization", "Bearer " + token);
        var response = new MockHttpServletResponse();
        assertFalse(interceptor.preHandle(request, response, new Object()));
        assertEquals(401, response.getStatus());
        verifyNoInteractions(traffic);
    }
}
