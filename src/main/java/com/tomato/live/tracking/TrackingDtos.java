package com.tomato.live.tracking;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.tomato.live.order.OrderStatus;

import java.time.Instant;
import java.util.UUID;

public final class TrackingDtos {

    private TrackingDtos() {}

    public record RiderLocationPoint(
            double lat,
            double lng,
            @JsonProperty("updated_at") Instant updatedAt
    ) {}

    public record EtaEstimate(
            @JsonProperty("distance_meters") int distanceMeters,
            @JsonProperty("eta_seconds") int etaSeconds,
            @JsonProperty("eta_minutes") int etaMinutes,
            @JsonProperty("estimated_arrival_at") Instant estimatedArrivalAt
    ) {}

    public record TrackingEvent(
            @JsonProperty("event_type") String eventType,
            @JsonProperty("order_id") UUID orderId,
            OrderStatus status,
            @JsonProperty("rider_id") UUID riderId,
            @JsonProperty("rider_location") RiderLocationPoint riderLocation,
            @JsonProperty("distance_meters") int distanceMeters,
            @JsonProperty("eta_seconds") int etaSeconds,
            @JsonProperty("eta_minutes") int etaMinutes,
            @JsonProperty("estimated_arrival_at") Instant estimatedArrivalAt,
            Instant timestamp
    ) {
        public boolean isTerminal() {
            return status == OrderStatus.DELIVERED || status == OrderStatus.CANCELLED;
        }
    }
}
