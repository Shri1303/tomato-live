package com.tomato.live.ratelimit;

import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Service;

import java.util.List;

@Service
public class RedisSlidingWindowRateLimiter {

    public record RateLimitDecision(
            boolean allowed,
            int limit,
            int remaining,
            long retryAfterSeconds
    ) {}

    private static final String SLIDING_WINDOW_LUA = """
            local prev_key = KEYS[1]
            local curr_key = KEYS[2]
            local limit = tonumber(ARGV[1])
            local window_sec = tonumber(ARGV[2])
            local elapsed_ratio = tonumber(ARGV[3])

            local prev_count = tonumber(redis.call('GET', prev_key) or '0')
            local curr_count = tonumber(redis.call('GET', curr_key) or '0')

            local weighted = (prev_count * (1.0 - elapsed_ratio)) + curr_count
            if weighted + 1.0 > limit then
                local retry_after = math.max(1, math.ceil(window_sec * (1.0 - elapsed_ratio)))
                return {0, 0, retry_after}
            end

            local new_curr = redis.call('INCR', curr_key)
            if new_curr == 1 then
                redis.call('EXPIRE', curr_key, window_sec * 2)
            end

            local new_weighted = (prev_count * (1.0 - elapsed_ratio)) + new_curr
            local remaining = math.max(0, math.floor(limit - new_weighted))
            return {1, remaining, 0}
            """;

    private final StringRedisTemplate redisTemplate;
    private final DefaultRedisScript<List> script;

    public RedisSlidingWindowRateLimiter(StringRedisTemplate redisTemplate) {
        this.redisTemplate = redisTemplate;
        this.script = new DefaultRedisScript<>();
        this.script.setScriptText(SLIDING_WINDOW_LUA);
        this.script.setResultType(List.class);
    }

    @SuppressWarnings("unchecked")
    public RateLimitDecision check(String bucket, String subjectKey, int limit, long windowSeconds) {
        long nowMillis = System.currentTimeMillis();
        long windowMillis = windowSeconds * 1000L;
        long currentWindow = nowMillis / windowMillis;
        long previousWindow = currentWindow - 1;
        double elapsedRatio = (double) (nowMillis % windowMillis) / (double) windowMillis;

        String keyPrefix = "tomato:rl:" + bucket + ":" + subjectKey + ":";
        List<String> keys = List.of(keyPrefix + previousWindow, keyPrefix + currentWindow);

        List<Number> result = redisTemplate.execute(
                script,
                keys,
                Integer.toString(limit),
                Long.toString(windowSeconds),
                Double.toString(elapsedRatio)
        );

        if (result == null || result.size() < 3) {
            return new RateLimitDecision(true, limit, limit, 0);
        }

        boolean allowed = result.get(0).longValue() == 1L;
        int remaining = result.get(1).intValue();
        long retryAfter = result.get(2).longValue();
        return new RateLimitDecision(allowed, limit, remaining, retryAfter);
    }
}
