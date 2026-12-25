package com.tomato.live.support;

import com.tomato.live.auth.CurrentActor;
import com.tomato.live.common.error.ApiException;
import com.tomato.live.location.RiderLocationService;
import com.tomato.live.support.SupportDtos.DelayClassification;
import com.tomato.live.support.SupportDtos.OrderDiagnosticSnapshot;
import com.tomato.live.tracking.TrackingDtos.TrackingEvent;
import com.tomato.live.tracking.TrackingService;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

public class OrderSupportTools {

    private final CurrentActor actor;
    private final SupportRepository supportRepository;
    private final RiderLocationService locationService;
    private final TrackingService trackingService;
    private final DelayClassifier delayClassifier;

    private final List<String> invokedTools = new ArrayList<>();
    private OrderDiagnosticSnapshot lastOrder;
    private TrackingEvent lastTracking;
    private DelayClassification lastClassification;

    public OrderSupportTools(
            CurrentActor actor,
            SupportRepository supportRepository,
            RiderLocationService locationService,
            TrackingService trackingService,
            DelayClassifier delayClassifier
    ) {
        this.actor = actor;
        this.supportRepository = supportRepository;
        this.locationService = locationService;
        this.trackingService = trackingService;
        this.delayClassifier = delayClassifier;
    }

    @Tool(description = "Fetch real-time order status, payment status, timestamps, and dispatch attempt counts from PostgreSQL for a given order UUID.")
    public Map<String, Object> getOrderSnapshot(
            @ToolParam(description = "The UUID of the order to look up") String orderId
    ) {
        invokedTools.add("getOrderSnapshot");
        UUID parsedId = parseUuidOrNull(orderId);
        if (parsedId == null) {
            return Map.of("found", false, "error", "Invalid order UUID format");
        }

        Optional<OrderDiagnosticSnapshot> opt = supportRepository.findOrderDiagnosticSnapshot(parsedId);
        if (opt.isEmpty()) {
            return Map.of("found", false, "order_id", parsedId.toString());
        }

        OrderDiagnosticSnapshot order = opt.get();
        enforceAccess(order);
        this.lastOrder = order;

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("found", true);
        out.put("order_id", order.orderId().toString());
        out.put("status", order.status().name());
        out.put("payment_status", order.paymentStatus().name());
        out.put("restaurant_name", order.restaurantName());
        out.put("rider_assigned", order.riderId() != null);
        out.put("total", order.total());
        out.put("placed_at", str(order.placedAt()));
        out.put("accepted_at", str(order.acceptedAt()));
        out.put("ready_at", str(order.readyAt()));
        out.put("picked_up_at", str(order.pickedUpAt()));
        out.put("delivered_at", str(order.deliveredAt()));
        out.put("total_dispatch_attempts", order.totalOfferAttempts());
        out.put("expired_dispatch_offers", order.expiredOffers());
        return out;
    }

    @Tool(description = "Fetch live rider coordinates, rider online status, remaining distance in meters, and current ETA in seconds and minutes for an order.")
    public Map<String, Object> getLiveTrackingAndEta(
            @ToolParam(description = "The UUID of the order to track") String orderId
    ) {
        invokedTools.add("getLiveTrackingAndEta");
        UUID parsedId = parseUuidOrNull(orderId);
        if (parsedId == null) {
            return Map.of("found", false, "error", "Invalid order UUID format");
        }

        Optional<OrderDiagnosticSnapshot> opt = supportRepository.findOrderDiagnosticSnapshot(parsedId);
        if (opt.isEmpty()) {
            return Map.of("found", false, "order_id", parsedId.toString());
        }

        OrderDiagnosticSnapshot order = opt.get();
        enforceAccess(order);
        this.lastOrder = order;

        TrackingEvent tracking = trackingService.computeCurrentSnapshot(parsedId);
        this.lastTracking = tracking;

        boolean riderOnline = order.riderId() != null && locationService.isOnline(order.riderId());

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("found", true);
        out.put("order_id", parsedId.toString());
        out.put("status", tracking.status().name());
        out.put("rider_assigned", tracking.riderId() != null);
        out.put("rider_online", riderOnline);
        out.put("distance_meters", tracking.distanceMeters());
        out.put("eta_seconds", tracking.etaSeconds());
        out.put("eta_minutes", tracking.etaMinutes());
        out.put("estimated_arrival_at", str(tracking.estimatedArrivalAt()));
        if (tracking.riderLocation() != null) {
            out.put("rider_lat", tracking.riderLocation().lat());
            out.put("rider_lng", tracking.riderLocation().lng());
        }
        return out;
    }

    @Tool(description = "Diagnose whether an order is delayed and return the structured ops delay reason code, delay minutes, and summary based on real database and Redis telemetry.")
    public Map<String, Object> diagnoseOrderDelay(
            @ToolParam(description = "The UUID of the order to diagnose") String orderId
    ) {
        invokedTools.add("diagnoseOrderDelay");
        UUID parsedId = parseUuidOrNull(orderId);
        if (parsedId == null) {
            return Map.of("found", false, "error", "Invalid order UUID format");
        }

        Optional<OrderDiagnosticSnapshot> opt = supportRepository.findOrderDiagnosticSnapshot(parsedId);
        if (opt.isEmpty()) {
            return Map.of("found", false, "order_id", parsedId.toString());
        }

        OrderDiagnosticSnapshot order = opt.get();
        enforceAccess(order);
        this.lastOrder = order;

        boolean riderOnline = order.riderId() != null && locationService.isOnline(order.riderId());
        DelayClassification classification = delayClassifier.classify(order, riderOnline, Instant.now());
        this.lastClassification = classification;

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("found", true);
        out.put("order_id", parsedId.toString());
        out.put("status", order.status().name());
        out.put("delay_reason", classification.reason().name());
        out.put("is_delayed", classification.isDelayed());
        out.put("delay_minutes", classification.delayMinutes());
        out.put("ops_summary", classification.opsSummary());
        return out;
    }

    public List<String> getInvokedTools() {
        return List.copyOf(invokedTools);
    }

    public OrderDiagnosticSnapshot getLastOrder() {
        return lastOrder;
    }

    public TrackingEvent getLastTracking() {
        return lastTracking;
    }

    public DelayClassification getLastClassification() {
        return lastClassification;
    }

    private void enforceAccess(OrderDiagnosticSnapshot order) {
        if (actor.isAdmin()) {
            return;
        }
        boolean allowed = switch (actor.role()) {
            case CUSTOMER -> order.customerId().equals(actor.id());
            case RESTAURANT -> order.restaurantId().equals(actor.id());
            case RIDER -> actor.id().equals(order.riderId());
            case ADMIN -> true;
        };
        if (!allowed) {
            throw ApiException.forbidden("FORBIDDEN", "You do not have permission to inspect this order");
        }
    }

    private static UUID parseUuidOrNull(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return UUID.fromString(raw.trim());
        } catch (IllegalArgumentException ex) {
            return null;
        }
    }

    private static String str(Instant instant) {
        return instant != null ? instant.toString() : null;
    }
}
