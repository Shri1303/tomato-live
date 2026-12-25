package com.tomato.live.support;

import com.tomato.live.auth.CurrentActor;
import com.tomato.live.auth.Role;
import com.tomato.live.common.error.ApiException;
import com.tomato.live.location.RiderLocationService;
import com.tomato.live.order.OrderStatus;
import com.tomato.live.support.SupportDtos.DelayClassification;
import com.tomato.live.support.SupportDtos.OpsDelayRecord;
import com.tomato.live.support.SupportDtos.OrderDiagnosticSnapshot;
import com.tomato.live.support.SupportDtos.SupportAskRequest;
import com.tomato.live.support.SupportDtos.SupportAskResponse;
import com.tomato.live.tracking.TrackingDtos.TrackingEvent;
import com.tomato.live.tracking.TrackingService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

@Service
public class SupportService {

    private static final Logger log = LoggerFactory.getLogger(SupportService.class);
    private static final Pattern UUID_PATTERN = Pattern.compile(
            "[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}");

    private static final String SYSTEM_PROMPT = """
            You are Tomato Live's order support assistant.
            Rules:
            1. ALWAYS call the provided tools before answering any question about an order.
            2. NEVER invent, guess, or embellish an order status, ETA, rider location, or delay reason.
            3. Only state statuses and ETA values explicitly returned by the tools.
            4. If a tool returns found=false, clearly state that the order was not found and do not claim any status.
            5. Keep answers concise (2-3 sentences), factual, and helpful.
            """;

    private final SupportRepository supportRepository;
    private final RiderLocationService locationService;
    private final TrackingService trackingService;
    private final DelayClassifier delayClassifier;
    private final ObjectProvider<ChatClient.Builder> chatClientBuilderProvider;
    private final String openAiApiKey;

    public SupportService(
            SupportRepository supportRepository,
            RiderLocationService locationService,
            TrackingService trackingService,
            DelayClassifier delayClassifier,
            ObjectProvider<ChatClient.Builder> chatClientBuilderProvider,
            @Value("${spring.ai.openai.api-key:not-configured}") String openAiApiKey
    ) {
        this.supportRepository = supportRepository;
        this.locationService = locationService;
        this.trackingService = trackingService;
        this.delayClassifier = delayClassifier;
        this.chatClientBuilderProvider = chatClientBuilderProvider;
        this.openAiApiKey = openAiApiKey;
    }

    public SupportAskResponse ask(SupportAskRequest request, CurrentActor actor) {
        String question = request.resolvedQuestion();
        if (question == null) {
            throw ApiException.badRequest("VALIDATION_ERROR", "question is required");
        }

        UUID targetOrderId = resolveOrderId(request.orderId(), question, actor);
        OrderSupportTools tools = new OrderSupportTools(
                actor, supportRepository, locationService, trackingService, delayClassifier);

        if (targetOrderId == null) {
            return new SupportAskResponse(
                    "I could not find an order associated with your request. Please provide a valid order_id.",
                    null, null, null, false, null, null, null,
                    List.of(), true, Instant.now()
            );
        }

        // Pre-verify authorization before invoking external LLM so forbidden probes fail fast with 403
        supportRepository.findOrderDiagnosticSnapshot(targetOrderId).ifPresent(order -> {
            if (!canView(order, actor)) {
                throw ApiException.forbidden("FORBIDDEN", "You do not have permission to inspect this order");
            }
        });

        String answer = null;
        if (isLiveLlmConfigured()) {
            answer = callLlmWithTools(targetOrderId, question, tools);
        }

        // Ensure real tools always run so status, ETA, and ops delay classification are 100% grounded
        if (tools.getLastOrder() == null) {
            tools.getOrderSnapshot(targetOrderId.toString());
        }
        OrderDiagnosticSnapshot order = tools.getLastOrder();

        if (order == null) {
            return new SupportAskResponse(
                    "I could not find order " + targetOrderId + ". Please verify your order ID.",
                    targetOrderId, null, null, false, null, null, null,
                    tools.getInvokedTools(), true, Instant.now()
            );
        }

        if (tools.getLastTracking() == null) {
            tools.getLiveTrackingAndEta(targetOrderId.toString());
        }
        if (tools.getLastClassification() == null) {
            tools.diagnoseOrderDelay(targetOrderId.toString());
        }

        TrackingEvent tracking = tools.getLastTracking();
        DelayClassification classification = tools.getLastClassification();

        if (answer == null || answer.isBlank()) {
            answer = synthesizeGroundedAnswer(order, tracking, classification);
        }

        supportRepository.logDelayClassification(
                order.orderId(), actor.id(), question, order.status(), classification);

        return new SupportAskResponse(
                answer,
                order.orderId(),
                order.status(),
                order.paymentStatus(),
                order.riderId() != null,
                tracking != null ? tracking.etaSeconds() : null,
                tracking != null ? tracking.etaMinutes() : null,
                classification,
                tools.getInvokedTools(),
                true,
                Instant.now()
        );
    }

    public List<OpsDelayRecord> getRecentDelays(DelayReason reason, int limit) {
        return supportRepository.findRecentDelayRecords(reason, limit);
    }

    private String callLlmWithTools(UUID orderId, String question, OrderSupportTools tools) {
        ChatClient.Builder builder = chatClientBuilderProvider.getIfAvailable();
        if (builder == null) {
            return null;
        }
        try {
            ChatClient chatClient = builder.build();
            String prompt = "Order ID: " + orderId + "\nCustomer question: " + question;
            return chatClient.prompt()
                    .system(SYSTEM_PROMPT)
                    .user(prompt)
                    .tools(tools)
                    .call()
                    .content();
        } catch (ApiException ex) {
            throw ex;
        } catch (Exception ex) {
            log.warn("LLM call failed for order {}, using deterministic tool-grounded response: {}",
                    orderId, ex.getMessage());
            return null;
        }
    }

    private String synthesizeGroundedAnswer(
            OrderDiagnosticSnapshot order,
            TrackingEvent tracking,
            DelayClassification classification
    ) {
        StringBuilder sb = new StringBuilder();
        sb.append("Your order from ").append(order.restaurantName())
                .append(" is currently ").append(order.status().name()).append(". ");

        switch (order.status()) {
            case PLACED -> {
                if (order.paymentStatus().name().equals("SUCCEEDED")) {
                    sb.append("Payment succeeded and we are waiting for the restaurant to confirm your order.");
                } else {
                    sb.append("Payment status is currently ").append(order.paymentStatus().name()).append(".");
                }
            }
            case ACCEPTED -> sb.append("The restaurant has accepted your order and is preparing your food.");
            case READY -> {
                if (order.riderId() != null) {
                    sb.append("A rider is assigned and heading to the restaurant for pickup.");
                } else {
                    sb.append("Your food is ready and we are assigning the nearest available rider.");
                }
            }
            case PICKED_UP -> sb.append("Your rider has picked up your order and is on the way to you.");
            case DELIVERED -> sb.append("Your order has been delivered.");
            case CANCELLED -> sb.append("Your order was cancelled")
                    .append(order.cancelReason() != null ? " (" + order.cancelReason() + ")." : ".");
        }

        if (tracking != null && order.status() != OrderStatus.DELIVERED && order.status() != OrderStatus.CANCELLED) {
            sb.append(" Current ETA is approximately ").append(tracking.etaMinutes()).append(" minute(s).");
        }

        if (classification.isDelayed()) {
            sb.append(" Delay reason: ").append(classification.opsSummary()).append(".");
        }

        return sb.toString();
    }

    private UUID resolveOrderId(UUID explicitOrderId, String question, CurrentActor actor) {
        if (explicitOrderId != null) {
            return explicitOrderId;
        }
        Matcher matcher = UUID_PATTERN.matcher(question);
        if (matcher.find()) {
            return UUID.fromString(matcher.group());
        }
        if (actor.role() == Role.CUSTOMER) {
            return supportRepository.findLatestOrderIdForCustomer(actor.id()).orElse(null);
        }
        return null;
    }

    private boolean isLiveLlmConfigured() {
        return openAiApiKey != null
                && !openAiApiKey.isBlank()
                && !"not-configured".equals(openAiApiKey);
    }

    private boolean canView(OrderDiagnosticSnapshot order, CurrentActor actor) {
        if (actor.isAdmin()) {
            return true;
        }
        return switch (actor.role()) {
            case CUSTOMER -> order.customerId().equals(actor.id());
            case RESTAURANT -> order.restaurantId().equals(actor.id());
            case RIDER -> actor.id().equals(order.riderId());
            case ADMIN -> true;
        };
    }
}
