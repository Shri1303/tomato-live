package com.tomato.live.common.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "tomato")
public record TomatoProperties(
        Jwt jwt,
        Eval eval,
        Payment payment,
        Dispatch dispatch,
        Rider rider
) {
    public record Jwt(String secret, String issuer, long ttlSeconds) {}
    public record Eval(boolean hooksEnabled) {}
    public record Payment(String webhookSecret, long maxTimestampDriftSeconds) {}
    public record Dispatch(long offerTtlSeconds, double searchRadiusKm, long sweeperIntervalMs) {}
    public record Rider(long offlineThresholdSeconds) {}
}
