package com.tomato.live.tracking;

import com.tomato.live.order.OrderStatus;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.connection.Message;
import org.springframework.data.redis.connection.MessageListener;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.util.Queue;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

@Component
public class TrackingPubSubSubscriber implements MessageListener {

    private static final Logger log = LoggerFactory.getLogger(TrackingPubSubSubscriber.class);

    private final TrackingEmitterRegistry emitterRegistry;
    private final ObjectMapper objectMapper;
    private final ExecutorService fanOutExecutor = Executors.newVirtualThreadPerTaskExecutor();
    private final ConcurrentHashMap<UUID, Queue<Runnable>> perOrderQueues = new ConcurrentHashMap<>();

    public TrackingPubSubSubscriber(TrackingEmitterRegistry emitterRegistry, ObjectMapper objectMapper) {
        this.emitterRegistry = emitterRegistry;
        this.objectMapper = objectMapper;
    }

    @Override
    public void onMessage(Message message, byte[] pattern) {
        // Copy channel and payload immediately so the Redis Pub/Sub I/O thread returns at once
        String channel = new String(message.getChannel(), StandardCharsets.UTF_8);
        if (!channel.startsWith(TrackingPubSubPublisher.CHANNEL_PREFIX)) {
            return;
        }

        UUID orderId;
        try {
            orderId = UUID.fromString(channel.substring(TrackingPubSubPublisher.CHANNEL_PREFIX.length()));
        } catch (IllegalArgumentException ex) {
            return;
        }

        String payload = new String(message.getBody(), StandardCharsets.UTF_8);
        enqueueForOrder(orderId, () -> deliver(orderId, payload));
    }

    @PreDestroy
    public void shutdown() {
        fanOutExecutor.shutdownNow();
    }

    private void enqueueForOrder(UUID orderId, Runnable task) {
        boolean[] shouldStart = {false};
        perOrderQueues.compute(orderId, (id, queue) -> {
            if (queue == null) {
                queue = new ConcurrentLinkedQueue<>();
                shouldStart[0] = true;
            }
            queue.add(task);
            return queue;
        });

        if (shouldStart[0]) {
            fanOutExecutor.execute(() -> drainOrderQueue(orderId));
        }
    }

    private void drainOrderQueue(UUID orderId) {
        while (!Thread.currentThread().isInterrupted()) {
            Runnable next = pollNextOrRemove(orderId);
            if (next == null) {
                return;
            }
            try {
                next.run();
            } catch (Exception ex) {
                log.warn("Failed to fan out tracking event for order {}: {}", orderId, ex.getMessage());
            }
        }
    }

    private Runnable pollNextOrRemove(UUID orderId) {
        Runnable[] polled = {null};
        perOrderQueues.computeIfPresent(orderId, (id, queue) -> {
            polled[0] = queue.poll();
            // Atomically remove the map entry only once the queue is completely drained
            return (polled[0] == null && queue.isEmpty()) ? null : queue;
        });
        return polled[0];
    }

    private void deliver(UUID orderId, String payload) {
        JsonNode root = objectMapper.readTree(payload);
        String eventType = root.hasNonNull("event_type") ? root.get("event_type").asText() : "update";
        String statusRaw = root.hasNonNull("status") ? root.get("status").asText() : "";
        boolean terminal = OrderStatus.DELIVERED.name().equals(statusRaw)
                || OrderStatus.CANCELLED.name().equals(statusRaw);

        emitterRegistry.broadcast(orderId, eventType, payload, terminal);
    }
}
