package com.tomato.live.ratelimit;

import com.tomato.live.common.error.ProblemDetailFactory;
import com.tomato.live.ratelimit.RedisSlidingWindowRateLimiter.RateLimitDecision;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.HandlerInterceptor;
import tools.jackson.databind.ObjectMapper;

@Component
public class RateLimitInterceptor implements HandlerInterceptor {

    private final RateLimitProperties props;
    private final RedisSlidingWindowRateLimiter rateLimiter;
    private final ObjectMapper objectMapper;

    public RateLimitInterceptor(
            RateLimitProperties props,
            RedisSlidingWindowRateLimiter rateLimiter,
            ObjectMapper objectMapper
    ) {
        this.props = props;
        this.rateLimiter = rateLimiter;
        this.objectMapper = objectMapper;
    }

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) throws Exception {
        if (!props.enabled()) {
            return true;
        }

        String path = request.getRequestURI();
        if (isExempt(path)) {
            return true;
        }

        String method = request.getMethod();
        BucketRule rule = resolveRule(method, path);
        String subject = resolveSubject(request);

        RateLimitDecision decision = rateLimiter.check(
                rule.bucket(), subject, rule.limit(), props.windowSeconds());

        response.setHeader("X-RateLimit-Limit", Integer.toString(decision.limit()));
        response.setHeader("X-RateLimit-Remaining", Integer.toString(decision.remaining()));

        if (!decision.allowed()) {
            response.setHeader("Retry-After", Long.toString(decision.retryAfterSeconds()));
            ProblemDetail problem = ProblemDetailFactory.create(
                    HttpStatus.TOO_MANY_REQUESTS,
                    "RATE_LIMIT_EXCEEDED",
                    "Rate limit exceeded for " + rule.bucket() + " endpoints. Retry after "
                            + decision.retryAfterSeconds() + " second(s).",
                    path
            );
            response.setStatus(HttpStatus.TOO_MANY_REQUESTS.value());
            response.setContentType(MediaType.APPLICATION_PROBLEM_JSON_VALUE);
            objectMapper.writeValue(response.getOutputStream(), problem);
            return false;
        }

        return true;
    }

    private BucketRule resolveRule(String method, String path) {
        if ("POST".equalsIgnoreCase(method) && path.equals("/api/support/ask")) {
            return new BucketRule("support", props.supportLimit());
        }
        if ("POST".equalsIgnoreCase(method) && path.startsWith("/api/riders/") && path.endsWith("/location")) {
            return new BucketRule("location", props.locationLimit());
        }
        if ("POST".equalsIgnoreCase(method) && path.equals("/api/orders")) {
            return new BucketRule("orders", props.ordersLimit());
        }
        return new BucketRule("default", props.defaultLimit());
    }

    private boolean isExempt(String path) {
        return !path.startsWith("/api/")
                || path.startsWith("/api/eval/")
                || path.equals("/api/payments/webhook");
    }

    private String resolveSubject(HttpServletRequest request) {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth != null && auth.getPrincipal() instanceof Jwt jwt && jwt.getSubject() != null) {
            return "actor:" + jwt.getSubject();
        }
        String forwarded = request.getHeader("X-Forwarded-For");
        if (forwarded != null && !forwarded.isBlank()) {
            return "ip:" + forwarded.split(",")[0].trim();
        }
        return "ip:" + request.getRemoteAddr();
    }

    private record BucketRule(String bucket, int limit) {}
}
