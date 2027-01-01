package com.velocache.middleware.security;

import io.jsonwebtoken.JwtParser;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.MalformedJwtException;
import io.jsonwebtoken.io.AbstractDeserializer;
import io.jsonwebtoken.security.Keys;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.json.JsonMapper;

import javax.crypto.SecretKey;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.Set;

@Component
public class JwtUtil {

    private static final Duration TOKEN_LIFETIME = Duration.ofHours(24);
    private static final Duration CLOCK_SKEW = Duration.ofSeconds(30);
    private final SecretKey secretKey;
    private final JwtParser parser;
    private final Clock clock;
    private final String issuer;
    private final String audience;

    public JwtUtil(@Value("${velocache.jwt-secret:}") String configuredSecret,
                   @Value("${velocache.jwt.allow-ephemeral:false}") boolean allowEphemeral,
                   @Value("${velocache.jwt.issuer:velocache}") String issuer,
                   @Value("${velocache.jwt.audience:velocache-api}") String audience,
                   Environment environment, Clock clock) {
        if (!hasText(issuer) || !hasText(audience)) {
            throw new IllegalStateException("JWT issuer and audience must be nonblank");
        }
        if (!hasText(configuredSecret)) {
            List<String> profiles = List.of(environment.getActiveProfiles());
            if (!allowEphemeral || !(profiles.contains("local") || profiles.contains("test"))
                    || !Set.of("local", "test", "dev").containsAll(profiles)) {
                throw new IllegalStateException("velocache.jwt-secret is required");
            }
            this.secretKey = Jwts.SIG.HS256.key().build();
            LoggerFactory.getLogger(JwtUtil.class).warn("Local ephemeral JWT signing is enabled. Tokens expire on restart.");
        } else {
            byte[] bytes = configuredSecret.getBytes(StandardCharsets.UTF_8);
            if (bytes.length < 32) {
                throw new IllegalStateException("velocache.jwt-secret must be at least 32 UTF-8 bytes long");
            }
            this.secretKey = Keys.hmacShaKeyFor(bytes);
        }
        this.issuer = issuer;
        this.audience = audience;
        this.clock = clock;
        this.parser = Jwts.parser().verifyWith(secretKey)
                .json(new StrictJwtJson())
                .requireIssuer(issuer).requireAudience(audience)
                .clock(() -> Date.from(clock.instant()))
                .clockSkewSeconds(CLOCK_SKEW.toSeconds())
                .build();
    }

    public String generateToken(String userId, String tenantId, List<String> roles) {
        if (!hasText(userId) || !isValidTenant(tenantId) || !nonblankStrings(roles)) {
            throw new IllegalArgumentException("Invalid token identity or roles");
        }
        Instant now = clock.instant();
        return Jwts.builder()
                .issuer(issuer)
                .audience().add(audience).and()
                .subject(userId)
                .claim("tenant_id", tenantId)
                .claim("roles", roles)
                .issuedAt(Date.from(now))
                .expiration(Date.from(now.plus(TOKEN_LIFETIME)))
                .signWith(secretKey)
                .compact();
    }

    public TenantAccess validateAndParse(String token) {
        if (token == null || token.isBlank()) {
            throw new MalformedJwtException("Missing token");
        }
        var claims = parser.parseSignedClaims(token).getPayload();
        String tenant = claims.get("tenant_id", String.class);
        List<?> roles = claims.get("roles", List.class);
        Date issuedAt = claims.getIssuedAt();
        Date expiration = claims.getExpiration();
        if (!hasText(claims.getSubject()) || !isValidTenant(tenant) || !nonblankStrings(roles)
                || issuedAt == null || expiration == null) {
            throw new MalformedJwtException("Invalid authentication claims");
        }
        Instant issued = issuedAt.toInstant();
        Instant expires = expiration.toInstant();
        Date notBefore = claims.getNotBefore();
        if (issued.isAfter(clock.instant().plus(CLOCK_SKEW)) || !expires.isAfter(issued)
                || (notBefore != null && !expiration.after(notBefore))
                || Duration.between(issued, expires).compareTo(TOKEN_LIFETIME) > 0) {
            throw new MalformedJwtException("Invalid token lifetime");
        }
        return new TenantAccess(tenant, roles.contains("USER"));
    }

    public static boolean isValidTenant(String tenant) {
        return hasText(tenant) && tenant.indexOf('\0') < 0
                && tenant.codePointCount(0, tenant.length()) <= 255;
    }

    private static boolean nonblankStrings(List<?> values) {
        return values != null && values.stream().allMatch(value -> value instanceof String text && hasText(text));
    }

    private static boolean hasText(String value) {
        return value != null && StandardCharsets.UTF_8.newEncoder().canEncode(value)
                && value.codePoints().anyMatch(c -> !Character.isWhitespace(c) && !Character.isSpaceChar(c));
    }

    // Validate the original JSON types before JJWT normalizes audiences and converts seconds to milliseconds.
    private static final class StrictJwtJson extends AbstractDeserializer<Map<String, ?>> {
        private static final JsonMapper JSON = JsonMapper.builder()
                .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
                .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                .build();

        @Override
        protected Map<String, ?> doDeserialize(Reader input) {
            Map<String, ?> fields = JSON.readValue(input, new TypeReference<>() {});
            if (fields == null || fields.keySet().stream().anyMatch(name -> !name.equals(name.trim()))) {
                throw new MalformedJwtException("Invalid JWT field name");
            }
            for (String name : List.of("iat", "exp", "nbf")) {
                if (fields.containsKey(name)) {
                    Object date = fields.get(name);
                    if (!(date instanceof Integer || date instanceof Long)) {
                        throw new MalformedJwtException("Expected whole epoch seconds");
                    }
                    Math.multiplyExact(((Number) date).longValue(), 1000L);
                }
            }
            Object audience = fields.get("aud");
            if (fields.containsKey("aud") && !(audience instanceof String value && hasText(value))
                    && !(audience instanceof List<?> values && !values.isEmpty() && nonblankStrings(values))) {
                throw new MalformedJwtException("Invalid audience");
            }
            return fields;
        }
    }

    public record TenantAccess(String tenantId, boolean hasUserPermission) {}
}
