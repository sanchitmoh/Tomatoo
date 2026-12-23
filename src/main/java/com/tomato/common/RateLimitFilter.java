package com.tomato.common;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.List;
import java.util.Map;

/**
 * Distributed Redis token-bucket rate limiter (Section 8 bonus):
 * - Customer writes: 60 req/min (burst 60, refill 1/s)
 * - Rider location pings: burst 5, refill 1/s
 * - Support ask: 10 req/min (burst 10, refill 1/6s)
 */
@Component
@ConditionalOnProperty(name = "tomato.rate-limit.enabled", havingValue = "true", matchIfMissing = true)
public class RateLimitFilter extends OncePerRequestFilter {

    private static final String TOKEN_BUCKET_LUA = """
            local key = KEYS[1]
            local capacity = tonumber(ARGV[1])
            local refill_per_ms = tonumber(ARGV[2])
            local now_ms = tonumber(ARGV[3])
            local data = redis.call('HMGET', key, 'tokens', 'ts')
            local tokens = tonumber(data[1])
            local last_ts = tonumber(data[2])
            if tokens == nil then
              tokens = capacity
              last_ts = now_ms
            else
              local elapsed = math.max(0, now_ms - last_ts)
              tokens = math.min(capacity, tokens + elapsed * refill_per_ms)
              last_ts = now_ms
            end
            if tokens >= 1 then
              tokens = tokens - 1
              redis.call('HMSET', key, 'tokens', tokens, 'ts', last_ts)
              redis.call('EXPIRE', key, 120)
              return {1, 0}
            else
              redis.call('HMSET', key, 'tokens', tokens, 'ts', last_ts)
              redis.call('EXPIRE', key, 120)
              local retry_sec = math.ceil((1 - tokens) / refill_per_ms / 1000)
              return {0, math.max(1, retry_sec)}
            end
            """;

    private static final Logger log = LoggerFactory.getLogger(RateLimitFilter.class);
    private static final DefaultRedisScript<List> SCRIPT = new DefaultRedisScript<>(TOKEN_BUCKET_LUA, List.class);

    private final StringRedisTemplate redis;
    private final ObjectMapper objectMapper;
    private final Clock clock;

    public RateLimitFilter(StringRedisTemplate redis, ObjectMapper objectMapper, Clock clock) {
        this.redis = redis;
        this.objectMapper = objectMapper;
        this.clock = clock;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request,
                                    HttpServletResponse response,
                                    FilterChain filterChain) throws ServletException, IOException {
        Rule rule = resolveRule(request);
        if (rule == null) {
            filterChain.doFilter(request, response);
            return;
        }

        List<?> result;
        try {
            result = redis.execute(
                    SCRIPT,
                    List.of(rule.key()),
                    String.valueOf(rule.capacity()),
                    String.valueOf(rule.refillPerMs()),
                    String.valueOf(clock.now().toEpochMilli())
            );
        } catch (DataAccessException ex) {
            if (rule.failClosed()) {
                log.error("OPS_ALERT rate_limiter_unavailable policy=fail_closed key={}: {}", rule.key(), ex.getMessage());
                response.setStatus(HttpStatus.SERVICE_UNAVAILABLE.value());
                response.setHeader("Retry-After", "5");
                response.setContentType(MediaType.APPLICATION_JSON_VALUE);
                objectMapper.writeValue(response.getOutputStream(),
                        ErrorResponse.of(ErrorCode.RATE_LIMITED, "Rate limiting service temporarily unavailable",
                                Map.of("retry_after_seconds", 5), RequestIdFilter.current()));
                return;
            }
            log.warn("OPS_ALERT rate_limiter_unavailable policy=fail_open key={}: {}", rule.key(), ex.getMessage());
            filterChain.doFilter(request, response);
            return;
        }

        boolean allowed = result != null && !result.isEmpty() && ((Number) result.get(0)).longValue() == 1L;
        if (!allowed) {
            long retryAfter = (result != null && result.size() > 1) ? ((Number) result.get(1)).longValue() : 1L;
            response.setStatus(ErrorCode.RATE_LIMITED.status().value());
            response.setHeader("Retry-After", String.valueOf(retryAfter));
            response.setContentType(MediaType.APPLICATION_JSON_VALUE);
            objectMapper.writeValue(response.getOutputStream(),
                    ErrorResponse.of(ErrorCode.RATE_LIMITED, "Too many requests",
                            Map.of("retry_after_seconds", retryAfter), RequestIdFilter.current()));
            return;
        }

        filterChain.doFilter(request, response);
    }

    private Rule resolveRule(HttpServletRequest request) {
        if (!"POST".equalsIgnoreCase(request.getMethod())) {
            return null;
        }
        String path = request.getRequestURI();

        // Unauthenticated auth endpoint rate limits (IP-based, fail-closed on Redis outage)
        // to mitigate brute-force and BCrypt-12 CPU DoS.
        if ("/api/auth/login".equals(path)) {
            return new Rule("rl:auth_login:" + request.getRemoteAddr(), 20, 20.0 / 60_000.0, true);
        }
        if ("/api/auth/signup".equals(path)) {
            return new Rule("rl:auth_signup:" + request.getRemoteAddr(), 10, 10.0 / 60_000.0, true);
        }

        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth == null || !(auth.getPrincipal() instanceof AuthenticatedActor actor)) {
            return null;
        }
        String subject = actor.id().toString();

        if (path.matches("/api/riders/[^/]+/location")) {
            return new Rule("rl:ping:" + subject, 5, 1.0 / 1000.0, false);
        }
        if ("/api/support/ask".equals(path)) {
            return new Rule("rl:support:" + subject, 10, 10.0 / 60_000.0, false);
        }
        if (actor.role() == Role.CUSTOMER && path.startsWith("/api/orders")) {
            return new Rule("rl:customer_write:" + subject, 60, 60.0 / 60_000.0, false);
        }
        return null;
    }

    private record Rule(String key, int capacity, double refillPerMs, boolean failClosed) {}
}
