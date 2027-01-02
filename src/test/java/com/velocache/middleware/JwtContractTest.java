package com.velocache.middleware;

import com.velocache.middleware.config.RateLimitProperties;
import com.velocache.middleware.controller.DataController;
import com.velocache.middleware.interceptor.RateLimitInterceptor;
import com.velocache.middleware.interceptor.TrafficTrackingInterceptor;
import com.velocache.middleware.security.JwtUtil;
import com.velocache.middleware.service.CacheAsideService;
import com.velocache.middleware.service.RedisSlidingWindowService;
import com.velocache.middleware.service.TenantTrafficService;
import io.jsonwebtoken.JwtException;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.beans.factory.BeanCreationException;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import tools.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static com.velocache.middleware.JwtRejectionRegressionTest.SECRET;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class JwtContractTest {
    private static final Instant NOW = Instant.parse("2027-01-01T12:00:00Z");
    private static final Clock CLOCK = Clock.fixed(NOW, ZoneOffset.UTC);
    private static final String ISSUER = "fixture-issuer";
    private static final String AUDIENCE = "fixture-api";
    private static final String TENANT = "Team:é";
    private static final ObjectMapper JSON = new ObjectMapper();

    private final TenantTrafficService traffic = mock(TenantTrafficService.class);
    private final RedisSlidingWindowService quotas = mock(RedisSlidingWindowService.class);
    private final CacheAsideService cache = mock(CacheAsideService.class);
    private final JwtUtil jwt = jwt(SECRET, false);
    private MockMvc mvc;

    @BeforeEach
    void setUp() {
        var auth = new TrafficTrackingInterceptor();
        ReflectionTestUtils.setField(auth, "jwtUtil", jwt);
        ReflectionTestUtils.setField(auth, "trafficService", traffic);
        var controller = new DataController();
        ReflectionTestUtils.setField(controller, "cacheAsideService", cache);
        ReflectionTestUtils.setField(controller, "opsKey", "");
        mvc = MockMvcBuilders.standaloneSetup(controller)
                .addInterceptors(auth, new RateLimitInterceptor(quotas,
                        new RateLimitProperties(100, java.time.Duration.ofMinutes(1), List.of())))
                .build();
    }

    @Test
    void validTokenUsesExactSignedTenantForEveryDownstreamCall() throws Exception {
        String tenant = " " + TENANT;
        when(cache.getOrLoad(tenant, "/fixture", false)).thenReturn("fixture-response");
        mvc.perform(get("/api/data").param("endpoint", "/fixture").param("tenantId", "ignored")
                        .header("X-Tenant-Id", "also-ignored")
                        .header("Authorization", "Bearer " + jwt.generateToken("subject", tenant, List.of("USER"))))
                .andExpect(status().isOk()).andExpect(content().string("fixture-response"));
        verify(traffic).recordRequest(tenant, "/api/data");
        verify(quotas).check(RedisSlidingWindowService.IdentityKind.TENANT, tenant, "/api/data");
        verify(cache).getOrLoad(tenant, "/fixture", false);
    }

    @ParameterizedTest
    @ValueSource(strings = {"exp", "iat", "iss", "aud", "sub", "tenant_id", "roles"})
    void requiredClaimsMustBePresent(String name) throws Exception {
        var claims = claims();
        claims.remove(name);
        rejected(signed(claims, SECRET), 401);
    }

    @Test
    void rejectsIncorrectIssuerAudienceAndSubject() throws Exception {
        rejectedWith("iss", "other-issuer");
        rejectedWith("aud", List.of("other-api"));
        rejectedWith("sub", "\u00a0");
        rejectedWith("sub", 17);
        rejectedWith("sub", "  ");
        rejectedWith("iss", List.of(ISSUER));
    }

    @Test
    void supportsExactAudienceAsStringOrMemberOfAStringArray() throws Exception {
        assertEquals(TENANT, jwt.validateAndParse(signed(with("aud", AUDIENCE), SECRET)).tenantId());
        assertEquals(TENANT, jwt.validateAndParse(signed(with("aud", List.of("other", AUDIENCE)), SECRET)).tenantId());
        rejectedWith("aud", "other-" + AUDIENCE);
        rejectedWith("aud", List.of(AUDIENCE, 17));
        rejectedWith("aud", List.of(AUDIENCE, " "));
        rejectedWith("aud", List.of());
    }

    @Test
    void rejectsInvalidTenantAndRoles() throws Exception {
        rejectedWith("tenant_id", "");
        rejectedWith("tenant_id", "\u2003");
        rejectedWith("tenant_id", 17);
        rejectedWith("tenant_id", "a\0b");
        rejectedWith("tenant_id", "a".repeat(256));
        rejectedWith("roles", "USER");
        rejectedWith("roles", List.of("USER", 17));
        rejectedWith("roles", List.of("USER", " "));
        rejectedWith("roles", Map.of("role", "USER"));
    }

    @Test
    void validatesLifetimeAndThirtySecondClockSkew() throws Exception {
        long now = NOW.getEpochSecond();
        rejectedWith("exp", now - 31);
        rejectedWith("iat", "invalid-timestamp");
        rejectedWith("iat", now + 31);
        rejectedWith("iat", now - 86_400);
        rejectedWith("iat", now + 5, "exp", now + 5);
        rejectedWith("nbf", now + 31);
        assertEquals(TENANT, jwt.validateAndParse(signed(with("iat", now + 30), SECRET)).tenantId());
        var nearExpiry = with("exp", now - 29);
        nearExpiry.put("iat", now - 100);
        assertEquals(TENANT, jwt.validateAndParse(signed(nearExpiry, SECRET)).tenantId());
    }

    @Test
    void rejectsEmptyValidityIntervalsEvenWithinClockSkew() throws Exception {
        long now = NOW.getEpochSecond();
        rejectedWith("nbf", now + 10, "exp", now + 5);
        rejectedWith("nbf", now + 5, "exp", now + 5);
        rejectedWith("iat", now + 5, "exp", now + 4);
    }

    @Test
    void rejectsStringTimestampsBeforeDateCoercion() throws Exception {
        rejectedWith("iat", Long.toString(NOW.getEpochSecond()));
        rejectedWith("exp", NOW.plusSeconds(60).toString());
        rejectedWith("nbf", Long.toString(NOW.getEpochSecond()));
    }

    @Test
    void rejectsOutOfRangeNumericDatesBeforeMillisecondConversion() throws Exception {
        long now = NOW.getEpochSecond();
        rejectedWith("exp", (1L << 61) + now + 60);
        rejectedWith("iat", (1L << 61) + now);
        rejectedWith("exp", now + 86_401);
    }

    @Test
    void rejectsWrongKeyTamperedSignatureAndUnsignedToken() throws Exception {
        rejected("", 401);
        rejected("   ", 401);
        rejected("invalid", 401);
        rejected(signed(claims(), "independent-fixture-signing-key-for-tests"), 401);
        String signedToken = signed(claims(), SECRET);
        int signature = signedToken.lastIndexOf('.') + 1;
        String replacement = signedToken.charAt(signature) == 'A' ? "B" : "A";
        rejected(signedToken.substring(0, signature) + replacement + signedToken.substring(signature + 1), 401);
        rejected(Jwts.builder().content(JSON.writeValueAsBytes(claims())).compact(), 401);
    }

    @Test
    void encryptedTokenIsRejectedBeforeProtectedWork() throws Exception {
        var encryptionKey = Jwts.ENC.A256GCM.key().build();
        String token = Jwts.builder().subject("fixture").encryptWith(encryptionKey, Jwts.ENC.A256GCM).compact();

        rejected(token, 401);
    }

    @Test
    void validCredentialsWithoutExactUserRoleReturn403() throws Exception {
        rejected(jwt.generateToken("subject", TENANT, List.of()), 403);
        rejected(jwt.generateToken("subject", TENANT, List.of("ADMIN", "user")), 403);
    }

    @Test
    void requiresPersistentKeyUnlessOptInAndLocalProfileAreBothPresent() {
        assertThrows(IllegalStateException.class, () -> jwt("", false));
        assertThrows(IllegalStateException.class, () -> jwt(" ".repeat(32), false));
        assertThrows(IllegalStateException.class, () -> jwt("short", true, "local"));
        assertThrows(IllegalStateException.class, () -> jwt("", true));
        assertThrows(IllegalStateException.class, () -> jwt("", false, "test"));
        assertThrows(IllegalStateException.class, () -> jwt("", true, "local", "prod"));
        assertThrows(IllegalStateException.class, () -> jwt("", true, "test", "production"));
        assertThrows(IllegalStateException.class, () -> jwt("", true, "test", "PROD"));
        assertThrows(IllegalStateException.class, () -> jwt("", true, "dev"));
        assertThrows(IllegalStateException.class, () -> jwt("", true, "local", "staging"));
        assertThrows(IllegalStateException.class, () -> jwt("x".repeat(31), false));
        assertDoesNotThrow(() -> jwt("", true, "dev", "local"));
        assertDoesNotThrow(() -> jwt("", true, "test", "local"));
        var ephemeral = jwt("", true, "local");
        String token = ephemeral.generateToken("subject", TENANT, List.of("USER"));
        assertTrue(ephemeral.validateAndParse(token).hasUserPermission());
        assertThrows(JwtException.class, () -> jwt("", true, "test").validateAndParse(token));
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "  ", "short"})
    void springStartupFailsWithMissingBlankOrShortKeys(String secret) {
        try (var context = new AnnotationConfigApplicationContext()) {
            var environment = new MockEnvironment();
            if (!secret.isEmpty()) {
                environment.setProperty("velocache.jwt-secret", secret);
            }
            context.setEnvironment(environment);
            context.registerBean(Clock.class, () -> CLOCK);
            context.register(JwtUtil.class);
            var error = assertThrows(BeanCreationException.class, context::refresh);
            assertInstanceOf(IllegalStateException.class, error.getMostSpecificCause());
            assertTrue(error.getMostSpecificCause().getMessage().contains("velocache.jwt-secret"));
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {32, 48, 64})
    void persistentKeysKeepTheirHmacCompatibilityAcrossStartup(int bytes) {
        String key = "é".repeat(bytes / 2);
        var signer = jwt(key, false);
        String token = signer.generateToken("subject", TENANT, List.of("USER"));
        assertEquals(TENANT, jwt(key, false).validateAndParse(token).tenantId());
        assertThrows(JwtException.class, () -> jwt("x".repeat(bytes), false).validateAndParse(token));
        var parsed = Jwts.parser().verifyWith(Keys.hmacShaKeyFor(key.getBytes(StandardCharsets.UTF_8)))
                .clock(() -> java.util.Date.from(NOW)).build().parseSignedClaims(token);
        assertEquals("HS" + bytes * 8, parsed.getHeader().getAlgorithm());
        assertEquals(NOW, parsed.getPayload().getIssuedAt().toInstant());
        assertEquals(NOW.plusSeconds(86_400), parsed.getPayload().getExpiration().toInstant());
    }

    private void rejectedWith(String name, Object value) throws Exception {
        rejected(signed(with(name, value), SECRET), 401);
    }

    private void rejectedWith(String first, Object value, String second, Object other) throws Exception {
        var claims = with(first, value);
        claims.put(second, other);
        rejected(signed(claims, SECRET), 401);
    }

    private void rejected(String token, int expectedStatus) throws Exception {
        mvc.perform(get("/api/data").param("endpoint", "/fixture").header("Authorization", "Bearer " + token))
                .andExpect(status().is(expectedStatus));
        verifyNoInteractions(traffic, quotas, cache);
    }

    private static Map<String, Object> with(String name, Object value) {
        var claims = claims();
        claims.put(name, value);
        return claims;
    }

    private static Map<String, Object> claims() {
        return new HashMap<>(Map.of("sub", "subject", "iss", ISSUER, "aud", List.of(AUDIENCE),
                "tenant_id", TENANT, "roles", List.of("USER"), "iat", NOW.getEpochSecond(),
                "exp", NOW.plusSeconds(60).getEpochSecond()));
    }

    private static String signed(Map<String, Object> claims, String key) {
        return Jwts.builder().content(JSON.writeValueAsBytes(claims))
                .signWith(Keys.hmacShaKeyFor(key.getBytes(StandardCharsets.UTF_8))).compact();
    }

    private static JwtUtil jwt(String secret, boolean ephemeral, String... profiles) {
        var env = new MockEnvironment();
        env.setActiveProfiles(profiles);
        return new JwtUtil(secret, ephemeral, ISSUER, AUDIENCE, env, CLOCK);
    }
}
