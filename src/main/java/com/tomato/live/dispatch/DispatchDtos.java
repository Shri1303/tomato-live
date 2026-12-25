package com.tomato.live.dispatch;

import com.fasterxml.jackson.annotation.JsonProperty;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

public final class DispatchDtos {

    private DispatchDtos() {}

    public record RiderOfferItem(
            @JsonProperty("offer_id") UUID offerId,
            @JsonProperty("order_id") UUID orderId,
            @JsonProperty("expires_at") Instant expiresAt
    ) {}

    public record RiderOffersResponse(List<RiderOfferItem> offers) {}

    public record AcceptOfferResponse(
            @JsonProperty("offer_id") UUID offerId,
            @JsonProperty("order_id") UUID orderId,
            @JsonProperty("rider_id") UUID riderId,
            String status,
            @JsonProperty("accepted_at") Instant acceptedAt
    ) {}
}
