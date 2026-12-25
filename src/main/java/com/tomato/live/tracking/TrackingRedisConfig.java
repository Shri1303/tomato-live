package com.tomato.live.tracking;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.listener.PatternTopic;
import org.springframework.data.redis.listener.RedisMessageListenerContainer;

@Configuration
public class TrackingRedisConfig {

    @Bean
    RedisMessageListenerContainer trackingRedisMessageListenerContainer(
            RedisConnectionFactory connectionFactory,
            TrackingPubSubSubscriber subscriber
    ) {
        RedisMessageListenerContainer container = new RedisMessageListenerContainer();
        container.setConnectionFactory(connectionFactory);
        container.addMessageListener(subscriber, new PatternTopic(TrackingPubSubPublisher.CHANNEL_PATTERN));
        return container;
    }
}
