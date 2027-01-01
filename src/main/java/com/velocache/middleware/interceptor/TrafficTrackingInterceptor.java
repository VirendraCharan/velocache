package com.velocache.middleware.interceptor;

import java.io.IOException;

import com.velocache.middleware.security.JwtUtil;
import com.velocache.middleware.service.TenantTrafficService;
import io.jsonwebtoken.JwtException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.HandlerInterceptor;

@Component
public class TrafficTrackingInterceptor implements HandlerInterceptor {

    private static final Logger logger = LoggerFactory.getLogger(TrafficTrackingInterceptor.class);

    @Autowired
    private TenantTrafficService trafficService;
    @Autowired
    private JwtUtil jwtUtil;

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) throws IOException {
        String authHeader = request.getHeader("Authorization");
        if (authHeader == null || !authHeader.startsWith("Bearer ")) {
            logger.warn("Rejecting request: missing or invalid Authorization header");
            return reject(response, HttpServletResponse.SC_UNAUTHORIZED, "Missing or invalid token");
        }

        String token = authHeader.substring(7);
        JwtUtil.TenantAccess access;
        try {
            access = jwtUtil.validateAndParse(token);
        } catch (JwtException e) {
            logger.warn("Rejecting request: JWT parse failure ({})", e.getClass().getName());
            return reject(response, HttpServletResponse.SC_UNAUTHORIZED, "Missing or invalid token");
        }

        if (!access.hasUserPermission()) {
            return reject(response, HttpServletResponse.SC_FORBIDDEN, "Insufficient token permissions");
        }

        String tenantId = access.tenantId();
        String endpoint = request.getRequestURI();
        request.setAttribute("tenantId", tenantId);
        trafficService.recordRequest(tenantId, endpoint);
        return true;
    }

    private boolean reject(HttpServletResponse response, int status, String message) throws IOException {
        response.setStatus(status);
        response.setContentType("application/json");
        response.getWriter().write("{\"message\":\"" + message + "\"}");
        return false;
    }
}
