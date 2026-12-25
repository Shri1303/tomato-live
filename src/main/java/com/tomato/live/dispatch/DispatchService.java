package com.tomato.live.dispatch;

import com.tomato.live.auth.CurrentActor;
import com.tomato.live.common.config.TomatoProperties;
import com.tomato.live.common.error.ApiException;
import com.tomato.live.dispatch.DispatchDtos.AcceptOfferResponse;
import com.tomato.live.dispatch.DispatchDtos.RiderOffersResponse;
import com.tomato.live.dispatch.DispatchOfferTxService.OfferOutcome;
import com.tomato.live.dispatch.DispatchRepository.OrderDispatchContext;
import com.tomato.live.location.LocationDtos.NearbyRider;
import com.tomato.live.location.RiderLocationService;
import com.tomato.live.order.OrderStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Service
public class DispatchService {

    private static final int MAX_GEO_CANDIDATES = 50;
    private static final Duration CONTENDED_RETRY_DELAY = Duration.ofMillis(200);
    private static final Duration NO_RIDER_RETRY_DELAY = Duration.ofMillis(1000);

    private final DispatchRepository dispatchRepository;
    private final DispatchOfferTxService offerTxService;
    private final RiderLocationService locationService;
    private final DispatchQueueService queueService;
    private final double searchRadiusKm;

    public DispatchService(
            DispatchRepository dispatchRepository,
            DispatchOfferTxService offerTxService,
            RiderLocationService locationService,
            DispatchQueueService queueService,
            TomatoProperties properties
    ) {
        this.dispatchRepository = dispatchRepository;
        this.offerTxService = offerTxService;
        this.locationService = locationService;
        this.queueService = queueService;
        this.searchRadiusKm = properties.dispatch().searchRadiusKm();
    }

    public void processDispatch(UUID orderId) {
        // Read order coordinates outside any long-lived DB transaction
        Optional<OrderDispatchContext> ctxOpt = dispatchRepository.findOrderDispatchContext(orderId);
        if (ctxOpt.isEmpty()) {
            return;
        }

        OrderDispatchContext ctx = ctxOpt.get();
        if (ctx.status() != OrderStatus.READY || ctx.riderId() != null) {
            return;
        }
        if (dispatchRepository.hasPendingOffer(orderId)) {
            return;
        }

        // Redis GEO + heartbeat filter happens outside the DB transaction
        List<NearbyRider> nearbyOnline = locationService.findNearbyOnlineRiders(
                ctx.restaurantLat(),
                ctx.restaurantLng(),
                searchRadiusKm,
                MAX_GEO_CANDIDATES
        );

        if (nearbyOnline.isEmpty()) {
            queueService.scheduleRetry(orderId, NO_RIDER_RETRY_DELAY);
            return;
        }

        OfferOutcome outcome = offerTxService.tryCreateOffer(orderId, nearbyOnline);
        switch (outcome) {
            case OFFERED, ALREADY_HANDLED -> { /* done */ }
            case CONTENDED -> queueService.scheduleRetry(orderId, CONTENDED_RETRY_DELAY);
            case NO_ELIGIBLE_RIDER -> queueService.scheduleRetry(orderId, NO_RIDER_RETRY_DELAY);
        }
    }

    @Transactional(readOnly = true)
    public RiderOffersResponse getActiveOffersForRider(UUID riderId, CurrentActor actor) {
        if (!actor.isAdmin() && !actor.id().equals(riderId)) {
            throw ApiException.forbidden("FORBIDDEN", "Riders can only view their own offers");
        }
        return new RiderOffersResponse(dispatchRepository.findActiveOffersForRider(riderId));
    }

    public AcceptOfferResponse acceptOffer(UUID riderId, UUID offerId, CurrentActor actor) {
        return offerTxService.acceptOffer(riderId, offerId, actor);
    }
}
