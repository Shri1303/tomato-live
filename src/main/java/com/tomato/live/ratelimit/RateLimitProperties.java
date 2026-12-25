package com.tomato.live.ratelimit;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "tomato.rate-limit")
public record RateLimitProperties(
        boolean enabled,
        long windowSeconds,
        int defaultLimit,
        int ordersLimit,
        int locationLimit,
        int supportLimit
) {
    public RateLimitProperties {
        if (windowSeconds <= 0) windowSeconds = 60;
        if (defaultLimit <= 0) defaultLimit = 300;
        if (ordersLimit <= 0) ordersLimit = 120;
        if (locationLimit <= 0) locationLimit = 60;
        if (supportLimit <= 0) supportLimit = 20;
    }
}
