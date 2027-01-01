package com.velocache.middleware.interceptor;

import com.velocache.middleware.config.RateLimitProperties;
import com.velocache.middleware.controller.PublicDemoController;
import com.velocache.middleware.dto.ErrorResponseDto;
import com.velocache.middleware.service.RedisSlidingWindowService;
import com.velocache.middleware.service.RedisSlidingWindowService.Decision;
import com.velocache.middleware.service.RedisSlidingWindowService.IdentityKind;
import tools.jackson.databind.json.JsonMapper;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.HandlerInterceptor;


@Component
public class RateLimitInterceptor implements HandlerInterceptor {

    private static final JsonMapper JSON_MAPPER = JsonMapper.builder().build();

    private final RedisSlidingWindowService slidingWindowService;
    private final RateLimitProperties properties;

    public RateLimitInterceptor(RedisSlidingWindowService slidingWindowService, RateLimitProperties properties) {
        this.slidingWindowService = slidingWindowService;
        this.properties = properties;
    }

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) throws Exception {
        String endpoint = request.getRequestURI();
        request.setAttribute("endpoint", endpoint);

        Object tenantAttribute = request.getAttribute("tenantId");
        Decision decision;
        if (tenantAttribute instanceof String tenantId && !tenantId.isBlank()) {
            decision = slidingWindowService.check(IdentityKind.TENANT, tenantId, endpoint);
        } else {
            decision = slidingWindowService.check(IdentityKind.IP, request.getRemoteAddr(), endpoint);
        }

        if (decision == Decision.EXHAUSTED) {
            long retryAfter = properties.retryAfterSeconds();
            response.setStatus(HttpStatus.TOO_MANY_REQUESTS.value());
            response.setHeader(HttpHeaders.RETRY_AFTER, Long.toString(retryAfter));
            response.setContentType("application/json");
            response.getWriter().write(JSON_MAPPER.writeValueAsString(new ErrorResponseDto("Rate limit exceeded", retryAfter)));
            return false;
        }
        if (decision == Decision.UNAVAILABLE && "POST".equals(request.getMethod())
                && handler instanceof HandlerMethod method
                && PublicDemoController.class.isAssignableFrom(method.getBeanType())) {
            response.setStatus(HttpServletResponse.SC_SERVICE_UNAVAILABLE);
            return false;
        }
        return true;
    }
}
