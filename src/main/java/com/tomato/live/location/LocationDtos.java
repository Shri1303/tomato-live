package com.tomato.live.location;

import com.fasterxml.jackson.annotation.JsonProperty;
import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.NotNull;

import java.time.Instant;
import java.util.UUID;

public final class LocationDtos {

    private LocationDtos() {}

    public record LocationUpdateRequest(
            @NotNull @DecimalMin("-90.0") @DecimalMax("90.0") Double lat,
            @NotNull @DecimalMin("-180.0") @DecimalMax("180.0") Double lng
    ) {}

    public record LocationUpdateResponse(
            @JsonProperty("rider_id") UUID riderId,
            double lat,
            double lng,
            String status,
            @JsonProperty("updated_at") Instant updatedAt
    ) {}

    public record NearbyRider(UUID riderId, double distanceMeters) {}

    public record RiderCoordinates(double lat, double lng, Instant updatedAt) {}
}
