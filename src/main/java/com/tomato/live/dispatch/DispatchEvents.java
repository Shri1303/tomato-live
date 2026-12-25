package com.tomato.live.dispatch;

import java.time.Instant;
import java.util.UUID;

public final class DispatchEvents {

    private DispatchEvents() {}

    public record OrderAssignedEvent(
            UUID orderId,
            UUID riderId,
            Instant assignedAt
    ) {}
}
