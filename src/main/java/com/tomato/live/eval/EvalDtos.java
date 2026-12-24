package com.tomato.live.eval;

import com.fasterxml.jackson.annotation.JsonProperty;
import jakarta.validation.Valid;
import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;

import java.util.List;
import java.util.UUID;

public final class EvalDtos {

    private EvalDtos() {}

    public record Coordinates(
            @NotNull @DecimalMin("-90.0") @DecimalMax("90.0") Double lat,
            @NotNull @DecimalMin("-180.0") @DecimalMax("180.0") Double lng
    ) {}

    public record EvalActorsRequest(
            @Min(0) @Max(500) Integer riders,
            @Min(0) @Max(500) Integer restaurants,
            @Min(0) @Max(500) Integer customers,
            @Valid Coordinates near,
            @JsonProperty("rider_capacity") @Min(1) @Max(20) Integer riderCapacity
    ) {
        public int riderCount() {
            return riders != null ? riders : 0;
        }

        public int restaurantCount() {
            return restaurants != null ? restaurants : 0;
        }

        public int customerCount() {
            return customers != null ? customers : 0;
        }

        public int resolvedCapacity() {
            return riderCapacity != null ? riderCapacity : 2;
        }

        public double baseLat() {
            return near != null ? near.lat() : 19.0760;
        }

        public double baseLng() {
            return near != null ? near.lng() : 72.8777;
        }
    }

    public record RiderActor(UUID id, String token, int capacity) {}
    public record RestaurantActor(UUID id, String token) {}
    public record CustomerActor(UUID id, String token) {}

    public record EvalActorsResponse(
            List<RiderActor> riders,
            List<RestaurantActor> restaurants,
            List<CustomerActor> customers
    ) {}
}
