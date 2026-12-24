package com.tomato.live.order;

import com.fasterxml.jackson.annotation.JsonProperty;
import jakarta.validation.Valid;
import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

public final class OrderDtos {

    private OrderDtos() {}

    public record OrderItem(
            @NotBlank String name,
            @Min(1) int quantity,
            @NotNull @DecimalMin("0.00") BigDecimal price
    ) {}

    public record DeliveryCoordinates(
            @NotNull @DecimalMin("-90.0") @DecimalMax("90.0") Double lat,
            @NotNull @DecimalMin("-180.0") @DecimalMax("180.0") Double lng
    ) {}

    public record CreateOrderRequest(
            @JsonProperty("restaurant_id") @NotNull UUID restaurantId,
            @Valid List<OrderItem> items,
            @DecimalMin("0.00") BigDecimal total,
            @JsonProperty("delivery_lat") @DecimalMin("-90.0") @DecimalMax("90.0") Double deliveryLat,
            @JsonProperty("delivery_lng") @DecimalMin("-180.0") @DecimalMax("180.0") Double deliveryLng,
            @Valid DeliveryCoordinates delivery,
            @JsonProperty("delivery_address") String deliveryAddress
    ) {}

    public record UpdateStatusRequest(
            @NotNull OrderStatus status,
            String reason
    ) {}

    public record OrderResponse(
            UUID id,
            OrderStatus status,
            BigDecimal total,
            @JsonProperty("payment_status") PaymentStatus paymentStatus,
            @JsonProperty("customer_id") UUID customerId,
            @JsonProperty("restaurant_id") UUID restaurantId,
            @JsonProperty("rider_id") UUID riderId,
            List<OrderItem> items,
            @JsonProperty("delivery_lat") double deliveryLat,
            @JsonProperty("delivery_lng") double deliveryLng,
            @JsonProperty("delivery_address") String deliveryAddress,
            @JsonProperty("placed_at") Instant placedAt,
            @JsonProperty("paid_at") Instant paidAt,
            @JsonProperty("accepted_at") Instant acceptedAt,
            @JsonProperty("ready_at") Instant readyAt,
            @JsonProperty("picked_up_at") Instant pickedUpAt,
            @JsonProperty("delivered_at") Instant deliveredAt,
            @JsonProperty("cancelled_at") Instant cancelledAt
    ) {}

    public record CreateOrderResult(OrderResponse order, boolean created) {}
}
