package com.tomato.live.payment;

import com.tomato.live.common.error.ApiException;
import com.tomato.live.order.OrderRepository;
import com.tomato.live.payment.PaymentDtos.PaymentWebhookEvent;
import com.tomato.live.payment.PaymentDtos.WebhookAckResponse;
import jakarta.validation.ConstraintViolation;
import jakarta.validation.Validator;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Set;
import java.util.UUID;

@Service
public class PaymentWebhookService {

    private final WebhookSignatureVerifier verifier;
    private final ObjectMapper objectMapper;
    private final Validator validator;
    private final JdbcClient jdbcClient;
    private final OrderRepository orderRepository;

    public PaymentWebhookService(
            WebhookSignatureVerifier verifier,
            ObjectMapper objectMapper,
            Validator validator,
            JdbcClient jdbcClient,
            OrderRepository orderRepository
    ) {
        this.verifier = verifier;
        this.objectMapper = objectMapper;
        this.validator = validator;
        this.jdbcClient = jdbcClient;
        this.orderRepository = orderRepository;
    }

    @Transactional
    public WebhookAckResponse handleWebhook(String signatureHeader, byte[] rawBody) {
        // 1. Verify HMAC-SHA256 signature and timestamp window on raw bytes first
        verifier.verify(signatureHeader, rawBody);

        // 2. Parse and validate JSON only after signature passes
        PaymentWebhookEvent event;
        try {
            event = objectMapper.readValue(rawBody, PaymentWebhookEvent.class);
        } catch (JacksonException ex) {
            throw ApiException.badRequest("INVALID_WEBHOOK_PAYLOAD", "Malformed payment webhook JSON");
        }

        Set<ConstraintViolation<PaymentWebhookEvent>> violations = validator.validate(event);
        if (!violations.isEmpty()) {
            String message = violations.iterator().next().getPropertyPath() + " " + violations.iterator().next().getMessage();
            throw ApiException.badRequest("VALIDATION_ERROR", "Invalid payment webhook payload: " + message);
        }

        UUID orderId = event.data().orderId();

        // 3. Lock order row so concurrent webhook + status transition serialize cleanly
        orderRepository.findByIdForUpdate(orderId)
                .orElseThrow(() -> ApiException.notFound("ORDER_NOT_FOUND", "Order not found for payment webhook"));

        // 4. Deduplicate event id atomically inside the same transaction
        String rawJson = new String(rawBody, StandardCharsets.UTF_8);
        int inserted = jdbcClient.sql("""
                INSERT INTO payment_events (id, order_id, event_type, amount, payload)
                VALUES (:id, :orderId, :eventType, :amount, CAST(:payload AS jsonb))
                ON CONFLICT (id) DO NOTHING
                """)
                .param("id", event.id())
                .param("orderId", orderId)
                .param("eventType", event.type())
                .param("amount", event.data().amount())
                .param("payload", rawJson)
                .update();

        if (inserted == 0) {
            return new WebhookAckResponse("already_processed", event.id(), orderId);
        }

        // 5. Apply payment state transition
        Instant now = Instant.now();
        switch (event.type()) {
            case "payment.succeeded" -> orderRepository.markPaymentSucceeded(orderId, now);
            case "payment.failed" -> orderRepository.markPaymentFailed(orderId, now);
            default -> {
                // Unknown event types are audited and acknowledged without mutating order state
            }
        }

        return new WebhookAckResponse("processed", event.id(), orderId);
    }
}
