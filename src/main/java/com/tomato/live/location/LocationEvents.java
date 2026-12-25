package com.tomato.live.location;

import java.time.Instant;
import java.util.UUID;

public final class LocationEvents {

    private LocationEvents() {}

    public record RiderLocationUpdatedEvent(
            UUID riderId,
            double lat,
            double lng,
            Instant updatedAt
    ) {}
}
