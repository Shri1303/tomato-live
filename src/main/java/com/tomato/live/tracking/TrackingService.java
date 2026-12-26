package com.tomato.live.tracking;

import com.tomato.live.auth.CurrentActor;
import com.tomato.live.common.error.ApiException;
import com.tomato.live.location.LocationDtos.RiderCoordinates;
import com.tomato.live.location.RiderLocationService;
import com.tomato.live.tracking.TrackingDtos.EtaEstimate;
import com.tomato.live.tracking.TrackingDtos.RiderLocationPoint;
import com.tomato.live.tracking.TrackingDtos.TrackingEvent;
import com.tomato.live.tracking.TrackingRepository.ActiveRiderOrder;
import com.tomato.live.tracking.TrackingRepository.OrderTrackingContext;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import tools.jackson.databind.ObjectMapper;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

@Service
public class TrackingService {

    private static final String RIDER_ACTIVE_ORDERS_KEY_PREFIX = "tomato:rider:active-orders:";
    private static final Duration ACTIVE_ORDERS_TTL = Duration.ofHours(12);

    private final TrackingRepository trackingRepository;
    private final RiderLocationService locationService;
    private final EtaCalculator etaCalculator;
    private final TrackingEmitterRegistry emitterRegistry;
    private final TrackingPubSubPublisher pubSubPublisher;
    private final StringRedisTemplate redisTemplate;
    private final ObjectMapper objectMapper;

    public TrackingService(
            TrackingRepository trackingRepository,
            RiderLocationService locationService,
            EtaCalculator etaCalculator,
            TrackingEmitterRegistry emitterRegistry,
            TrackingPubSubPublisher pubSubPublisher,
            StringRedisTemplate redisTemplate,
            ObjectMapper objectMapper
    ) {
        this.trackingRepository = trackingRepository;
        this.locationService = locationService;
        this.etaCalculator = etaCalculator;
        this.emitterRegistry = emitterRegistry;
        this.pubSubPublisher = pubSubPublisher;
        this.redisTemplate = redisTemplate;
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

    @EventListener(ApplicationReadyEvent.class)
    public void hydrateActiveRiderSets() {
        List<ActiveRiderOrder> active = trackingRepository.findAllActiveRiderOrders();
        for (ActiveRiderOrder pair : active) {
            markRiderOrderAssigned(pair.riderId(), pair.orderId());
        }
    }

    public void markRiderOrderAssigned(UUID riderId, UUID orderId) {
        if (riderId == null || orderId == null) {
            return;
        }
        String key = activeOrdersKey(riderId);
        redisTemplate.opsForSet().add(key, orderId.toString());
        redisTemplate.expire(key, ACTIVE_ORDERS_TTL);
    }

    public void markRiderOrderFinished(UUID riderId, UUID orderId) {
        if (riderId == null || orderId == null) {
            return;
        }
        redisTemplate.opsForSet().remove(activeOrdersKey(riderId), orderId.toString());
    }

    public void publishRiderLocationUpdate(UUID riderId, double lat, double lng, Instant updatedAt) {
        String key = activeOrdersKey(riderId);
        Long activeCount = redisTemplate.opsForSet().size(key);
        if (activeCount == null || activeCount == 0L) {
            return;
        }
        List<OrderTrackingContext> activeOrders = trackingRepository.findActiveOrdersForRider(riderId);
        if (activeOrders.isEmpty()) {
            redisTemplate.delete(key);
            return;
        }
        RiderCoordinates coords = new RiderCoordinates(lat, lng, updatedAt);
        for (OrderTrackingContext ctx : activeOrders) {
            TrackingEvent event = buildEvent("location_update", ctx, coords, updatedAt);
            pubSubPublisher.publish(event);
        }
    }

    private static String activeOrdersKey(UUID riderId) {
        return RIDER_ACTIVE_ORDERS_KEY_PREFIX + riderId;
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
