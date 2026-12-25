package com.tomato.live.tracking;

import com.tomato.live.auth.CurrentActor;
import com.tomato.live.common.error.ApiException;
import com.tomato.live.location.LocationDtos.RiderCoordinates;
import com.tomato.live.location.RiderLocationService;
import com.tomato.live.tracking.TrackingDtos.EtaEstimate;
import com.tomato.live.tracking.TrackingDtos.RiderLocationPoint;
import com.tomato.live.tracking.TrackingDtos.TrackingEvent;
import com.tomato.live.tracking.TrackingRepository.OrderTrackingContext;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import tools.jackson.databind.ObjectMapper;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

@Service
public class TrackingService {

    private final TrackingRepository trackingRepository;
    private final RiderLocationService locationService;
    private final EtaCalculator etaCalculator;
    private final TrackingEmitterRegistry emitterRegistry;
    private final TrackingPubSubPublisher pubSubPublisher;
    private final ObjectMapper objectMapper;

    public TrackingService(
            TrackingRepository trackingRepository,
            RiderLocationService locationService,
            EtaCalculator etaCalculator,
            TrackingEmitterRegistry emitterRegistry,
            TrackingPubSubPublisher pubSubPublisher,
            ObjectMapper objectMapper
    ) {
        this.trackingRepository = trackingRepository;
        this.locationService = locationService;
        this.etaCalculator = etaCalculator;
        this.emitterRegistry = emitterRegistry;
        this.pubSubPublisher = pubSubPublisher;
        this.objectMapper = objectMapper;
    }

    public SseEmitter subscribe(UUID orderId, CurrentActor actor) {
        OrderTrackingContext ctx = trackingRepository.findOrderTrackingContext(orderId)
                .orElseThrow(() -> ApiException.notFound("ORDER_NOT_FOUND", "Order not found"));

        if (!canTrack(ctx, actor)) {
            throw ApiException.forbidden("FORBIDDEN", "You do not have permission to track this order");
        }

        RiderCoordinates riderCoords = ctx.riderId() != null
                ? locationService.getLatestCoordinates(ctx.riderId()).orElse(null)
                : null;

        TrackingEvent snapshot = buildEvent("snapshot", ctx, riderCoords, Instant.now());
        String snapshotJson = objectMapper.writeValueAsString(snapshot);

        // DB query completed above; zero JDBC connections are held while streaming
        return emitterRegistry.createAndRegister(orderId, snapshot.eventType(), snapshotJson, snapshot.isTerminal());
    }

    public TrackingEvent computeCurrentSnapshot(UUID orderId) {
        OrderTrackingContext ctx = trackingRepository.findOrderTrackingContext(orderId)
                .orElseThrow(() -> ApiException.notFound("ORDER_NOT_FOUND", "Order not found"));
        RiderCoordinates riderCoords = ctx.riderId() != null
                ? locationService.getLatestCoordinates(ctx.riderId()).orElse(null)
                : null;
        return buildEvent("snapshot", ctx, riderCoords, Instant.now());
    }

    public void publishOrderEvent(UUID orderId, String eventType, Instant occurredAt) {
        trackingRepository.findOrderTrackingContext(orderId).ifPresent(ctx -> {
            RiderCoordinates riderCoords = ctx.riderId() != null
                    ? locationService.getLatestCoordinates(ctx.riderId()).orElse(null)
                    : null;
            TrackingEvent event = buildEvent(eventType, ctx, riderCoords, occurredAt);
            pubSubPublisher.publish(event);
        });
    }

    public void publishRiderLocationUpdate(UUID riderId, double lat, double lng, Instant updatedAt) {
        List<OrderTrackingContext> activeOrders = trackingRepository.findActiveOrdersForRider(riderId);
        if (activeOrders.isEmpty()) {
            return;
        }
        RiderCoordinates coords = new RiderCoordinates(lat, lng, updatedAt);
        for (OrderTrackingContext ctx : activeOrders) {
            TrackingEvent event = buildEvent("location_update", ctx, coords, updatedAt);
            pubSubPublisher.publish(event);
        }
    }

    private TrackingEvent buildEvent(
            String eventType,
            OrderTrackingContext ctx,
            RiderCoordinates riderCoords,
            Instant now
    ) {
        EtaEstimate eta = etaCalculator.estimate(
                ctx.status(),
                ctx.restaurantLat(),
                ctx.restaurantLng(),
                ctx.deliveryLat(),
                ctx.deliveryLng(),
                riderCoords,
                now
        );

        RiderLocationPoint point = riderCoords != null
                ? new RiderLocationPoint(riderCoords.lat(), riderCoords.lng(), riderCoords.updatedAt())
                : null;

        return new TrackingEvent(
                eventType,
                ctx.orderId(),
                ctx.status(),
                ctx.riderId(),
                point,
                eta.distanceMeters(),
                eta.etaSeconds(),
                eta.etaMinutes(),
                eta.estimatedArrivalAt(),
                now
        );
    }

    private boolean canTrack(OrderTrackingContext ctx, CurrentActor actor) {
        if (actor.isAdmin()) {
            return true;
        }
        return switch (actor.role()) {
            case CUSTOMER -> ctx.customerId().equals(actor.id());
            case RESTAURANT -> ctx.restaurantId().equals(actor.id());
            case RIDER -> actor.id().equals(ctx.riderId());
            case ADMIN -> true;
        };
    }
}
