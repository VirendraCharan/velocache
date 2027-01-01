package com.velocache.middleware.controller;

import com.velocache.middleware.security.JwtUtil;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.List;

@RestController
// This endpoint hands out tokens, so it must only exist when the dev profile is active.
@Profile("dev")
public class DevTokenController {

    private final String devTokenSecret;
    private final JwtUtil jwtUtil;

    public DevTokenController(@Value("${velocache.dev-token-secret:}") String devTokenSecret,
                              JwtUtil jwtUtil, Environment environment) {
        for (String profile : environment.getActiveProfiles()) {
            if ("prod".equalsIgnoreCase(profile) || "production".equalsIgnoreCase(profile)) {
                throw new IllegalStateException("Development token issuance cannot run with a production profile");
            }
        }
        if (!StandardCharsets.UTF_8.newEncoder().canEncode(devTokenSecret)
                || devTokenSecret.codePoints().allMatch(c -> Character.isWhitespace(c) || Character.isSpaceChar(c))) {
            throw new IllegalStateException("velocache.dev-token-secret is required for the dev profile");
        }
        this.devTokenSecret = devTokenSecret;
        this.jwtUtil = jwtUtil;
    }

    @PostMapping("/api/dev/token")
    public ResponseEntity<String> issueToken(
            @RequestHeader(value = "X-Dev-Secret", required = false) String secret,
            @RequestParam String tenantId) {
        if (secret == null || !MessageDigest.isEqual(devTokenSecret.getBytes(StandardCharsets.UTF_8),
                secret.getBytes(StandardCharsets.UTF_8))) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).cacheControl(CacheControl.noStore()).body("Wrong knock");
        }
        if (!JwtUtil.isValidTenant(tenantId)) {
            return ResponseEntity.badRequest().cacheControl(CacheControl.noStore()).body("Invalid tenant identity");
        }
        String token = jwtUtil.generateToken("sim-user-" + tenantId, tenantId, List.of("USER"));
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(token);
    }
}
