package com.tomato.live.tracking;

import com.tomato.live.order.OrderStatus;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.connection.Message;
import org.springframework.data.redis.connection.MessageListener;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.util.UUID;

@Component
public class TrackingPubSubSubscriber implements MessageListener {

    private static final Logger log = LoggerFactory.getLogger(TrackingPubSubSubscriber.class);

    private final TrackingEmitterRegistry emitterRegistry;
    private final ObjectMapper objectMapper;

    public TrackingPubSubSubscriber(TrackingEmitterRegistry emitterRegistry, ObjectMapper objectMapper) {
        this.emitterRegistry = emitterRegistry;
        this.objectMapper = objectMapper;
    }

    @Override
    public void onMessage(Message message, byte[] pattern) {
        try {
            String channel = new String(message.getChannel(), StandardCharsets.UTF_8);
            if (!channel.startsWith(TrackingPubSubPublisher.CHANNEL_PREFIX)) {
                return;
            }
            UUID orderId = UUID.fromString(channel.substring(TrackingPubSubPublisher.CHANNEL_PREFIX.length()));
            String payload = new String(message.getBody(), StandardCharsets.UTF_8);

            JsonNode root = objectMapper.readTree(payload);
            String eventType = root.hasNonNull("event_type") ? root.get("event_type").asText() : "update";
            String statusRaw = root.hasNonNull("status") ? root.get("status").asText() : "";
            boolean terminal = OrderStatus.DELIVERED.name().equals(statusRaw)
                    || OrderStatus.CANCELLED.name().equals(statusRaw);

            emitterRegistry.broadcast(orderId, eventType, payload, terminal);
        } catch (Exception ex) {
            log.warn("Failed to fan out tracking pub/sub message: {}", ex.getMessage());
        }
    }
}
