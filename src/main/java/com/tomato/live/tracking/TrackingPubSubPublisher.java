package com.tomato.live.tracking;

import com.tomato.live.tracking.TrackingDtos.TrackingEvent;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

import java.util.UUID;

@Component
public class TrackingPubSubPublisher {

    public static final String CHANNEL_PREFIX = "tomato:track:order:";
    public static final String CHANNEL_PATTERN = CHANNEL_PREFIX + "*";

    private final StringRedisTemplate redisTemplate;
    private final ObjectMapper objectMapper;

    public TrackingPubSubPublisher(StringRedisTemplate redisTemplate, ObjectMapper objectMapper) {
        this.redisTemplate = redisTemplate;
        this.objectMapper = objectMapper;
    }

    public void publish(TrackingEvent event) {
        String channel = channelFor(event.orderId());
        String payload = objectMapper.writeValueAsString(event);
        redisTemplate.convertAndSend(channel, payload);
    }

    public static String channelFor(UUID orderId) {
        return CHANNEL_PREFIX + orderId;
    }
}
