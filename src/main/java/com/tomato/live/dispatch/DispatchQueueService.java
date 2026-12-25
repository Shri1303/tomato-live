package com.tomato.live.dispatch;

import org.redisson.api.RBlockingQueue;
import org.redisson.api.RedissonClient;
import org.redisson.client.codec.StringCodec;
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

    private final RBlockingQueue<String> dispatchQueue;
    private final StringRedisTemplate redisTemplate;

    public DispatchQueueService(RedissonClient redissonClient, StringRedisTemplate redisTemplate) {
        this.dispatchQueue = redissonClient.getBlockingQueue(DISPATCH_QUEUE_KEY, StringCodec.INSTANCE);
        this.redisTemplate = redisTemplate;
    }

    public void enqueueImmediate(UUID orderId) {
        String id = orderId.toString();
        redisTemplate.opsForZSet().remove(RETRY_ZSET_KEY, id);
        dispatchQueue.offer(id);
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
                dispatchQueue.offer(orderId);
                promoted++;
            }
        }
        return promoted;
    }

    public UUID pollNext(long timeout, TimeUnit unit) throws InterruptedException {
        String value = dispatchQueue.poll(timeout, unit);
        return value != null ? UUID.fromString(value) : null;
    }
}
