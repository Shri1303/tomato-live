package com.tomato.live.order;

import java.time.Instant;
import java.util.UUID;

public final class OrderEvents {

    private OrderEvents() {}

    public record OrderReadyEvent(
            UUID orderId,
            UUID restaurantId,
            double restaurantLat,
            double restaurantLng,
            Instant readyAt
    ) {}

    public record OrderStatusChangedEvent(
            UUID orderId,
            OrderStatus fromStatus,
            OrderStatus toStatus,
            UUID riderId,
            Instant occurredAt
    ) {}
}
