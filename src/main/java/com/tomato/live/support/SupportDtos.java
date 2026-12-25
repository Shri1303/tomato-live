package com.tomato.live.support;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.tomato.live.order.OrderStatus;
import com.tomato.live.order.PaymentStatus;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

public final class SupportDtos {

    private SupportDtos() {}

    public record SupportAskRequest(
            @JsonProperty("order_id") UUID orderId,
            String question,
            String message
    ) {
        public String resolvedQuestion() {
            if (question != null && !question.isBlank()) {
                return question.trim();
            }
            if (message != null && !message.isBlank()) {
                return message.trim();
            }
            return null;
        }
    }

    public record DelayClassification(
            DelayReason reason,
            @JsonProperty("is_delayed") boolean isDelayed,
            @JsonProperty("delay_minutes") int delayMinutes,
            @JsonProperty("ops_summary") String opsSummary
    ) {}

    public record SupportAskResponse(
            String answer,
            @JsonProperty("order_id") UUID orderId,
            OrderStatus status,
            @JsonProperty("payment_status") PaymentStatus paymentStatus,
            @JsonProperty("rider_assigned") boolean riderAssigned,
            @JsonProperty("eta_seconds") Integer etaSeconds,
            @JsonProperty("eta_minutes") Integer etaMinutes,
            @JsonProperty("delay_classification") DelayClassification delayClassification,
            @JsonProperty("tools_called") List<String> toolsCalled,
            boolean grounded,
            @JsonProperty("answered_at") Instant answeredAt
    ) {}

    public record OpsDelayRecord(
            long id,
            @JsonProperty("order_id") UUID orderId,
            @JsonProperty("order_status") OrderStatus orderStatus,
            @JsonProperty("delay_reason") DelayReason delayReason,
            @JsonProperty("is_delayed") boolean isDelayed,
            @JsonProperty("delay_minutes") int delayMinutes,
            @JsonProperty("ops_summary") String opsSummary,
            @JsonProperty("created_at") Instant createdAt
    ) {}

    public record OrderDiagnosticSnapshot(
            UUID orderId,
            UUID customerId,
            UUID restaurantId,
            String restaurantName,
            UUID riderId,
            OrderStatus status,
            PaymentStatus paymentStatus,
            BigDecimal total,
            Instant placedAt,
            Instant paidAt,
            Instant acceptedAt,
            Instant readyAt,
            Instant pickedUpAt,
            Instant deliveredAt,
            Instant cancelledAt,
            String cancelReason,
            int totalOfferAttempts,
            int expiredOffers,
            int pendingOffers,
            Instant riderAssignedAt
    ) {}
}
