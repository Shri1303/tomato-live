package com.tomato.live.dispatch;

import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

@Service
public class DispatchQueueService {

    public static final String DISPATCH_QUEUE_KEY = "tomato:dispatch:queue";
    public static final String RETRY_ZSET_KEY = "tomato:dispatch:retry";

    private final StringRedisTemplate redisTemplate;

    public DispatchQueueService(StringRedisTemplate redisTemplate) {
        this.redisTemplate = redisTemplate;
    }

    public void enqueueImmediate(UUID orderId) {
        String id = orderId.toString();
        redisTemplate.opsForZSet().remove(RETRY_ZSET_KEY, id);
        redisTemplate.opsForList().leftPush(DISPATCH_QUEUE_KEY, id);
    }

    public void scheduleRetry(UUID orderId, Duration delay) {
        double executeAtMillis = System.currentTimeMillis() + Math.max(50L, delay.toMillis());
        redisTemplate.opsForZSet().add(RETRY_ZSET_KEY, orderId.toString(), executeAtMillis);
    }

    public boolean isScheduledForRetry(UUID orderId) {
        return redisTemplate.opsForZSet().score(RETRY_ZSET_KEY, orderId.toString()) != null;
    }

    public int promoteDueRetries(int batchSize) {
        double nowMillis = System.currentTimeMillis();
        Set<String> dueOrderIds = redisTemplate.opsForZSet()
                .rangeByScore(RETRY_ZSET_KEY, 0, nowMillis, 0, batchSize);

        if (dueOrderIds == null || dueOrderIds.isEmpty()) {
            return 0;
        }

        int promoted = 0;
        for (String orderId : dueOrderIds) {
            // Atomic ZREM ensures only one instance promotes a given retry entry
            Long removed = redisTemplate.opsForZSet().remove(RETRY_ZSET_KEY, orderId);
            if (removed != null && removed > 0) {
                redisTemplate.opsForList().leftPush(DISPATCH_QUEUE_KEY, orderId);
                promoted++;
            }
        }
        return promoted;
    }

    public UUID pollNext(long timeout, TimeUnit unit) {
        // Clamp to >= 1s so Redis BRPOP never receives 0 (block forever)
        Duration effectiveTimeout = Duration.ofSeconds(Math.max(1L, unit.toSeconds(timeout)));
        String value = redisTemplate.opsForList().rightPop(DISPATCH_QUEUE_KEY, effectiveTimeout);
        return value != null ? UUID.fromString(value) : null;
    }
}
