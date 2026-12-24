package com.tomato.live.payment;

import com.fasterxml.jackson.annotation.JsonProperty;
import jakarta.validation.Valid;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;

import java.math.BigDecimal;
import java.util.UUID;

public final class PaymentDtos {

    private PaymentDtos() {}

    public record PaymentWebhookEvent(
            @NotBlank String id,
            @NotBlank String type,
            @NotNull @Valid PaymentEventData data
    ) {}

    public record PaymentEventData(
            @JsonProperty("order_id") @NotNull UUID orderId,
            @NotNull @DecimalMin("0.00") BigDecimal amount
    ) {}

    public record WebhookAckResponse(
            String status,
            @JsonProperty("event_id") String eventId,
            @JsonProperty("order_id") UUID orderId
    ) {}
}
