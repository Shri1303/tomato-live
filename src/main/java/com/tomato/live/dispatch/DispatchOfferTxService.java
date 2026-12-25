package com.tomato.live.dispatch;

import com.tomato.live.auth.CurrentActor;
import com.tomato.live.common.config.TomatoProperties;
import com.tomato.live.common.error.ApiException;
import com.tomato.live.dispatch.DispatchDtos.AcceptOfferResponse;
import com.tomato.live.dispatch.DispatchEvents.OrderAssignedEvent;
import com.tomato.live.dispatch.DispatchRepository.LockedOrder;
import com.tomato.live.dispatch.DispatchRepository.LockedRider;
import com.tomato.live.dispatch.DispatchRepository.OfferRecord;
import com.tomato.live.location.LocationDtos.NearbyRider;
import com.tomato.live.order.OrderStatus;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

@Service
public class DispatchOfferTxService {

    public enum OfferOutcome {
        OFFERED,
        ALREADY_HANDLED,
        CONTENDED,
        NO_ELIGIBLE_RIDER
    }

    private final DispatchRepository dispatchRepository;
    private final ApplicationEventPublisher eventPublisher;
    private final long offerTtlSeconds;

    public DispatchOfferTxService(
            DispatchRepository dispatchRepository,
            ApplicationEventPublisher eventPublisher,
            TomatoProperties properties
    ) {
        this.dispatchRepository = dispatchRepository;
        this.eventPublisher = eventPublisher;
        this.offerTtlSeconds = properties.dispatch().offerTtlSeconds();
    }

    @Transactional
    public OfferOutcome tryCreateOffer(UUID orderId, List<NearbyRider> candidates) {
        // 1. Lock order row FIRST
        Optional<LockedOrder> orderOpt = dispatchRepository.lockOrderForUpdate(orderId);
        if (orderOpt.isEmpty()) {
            return OfferOutcome.ALREADY_HANDLED;
        }

        LockedOrder order = orderOpt.get();
        if (order.status() != OrderStatus.READY || order.riderId() != null) {
            return OfferOutcome.ALREADY_HANDLED;
        }
        if (dispatchRepository.hasPendingOffer(orderId)) {
            return OfferOutcome.ALREADY_HANDLED;
        }

        // 2. Exclude riders previously offered this order
        Set<UUID> alreadyOffered = dispatchRepository.findAlreadyOfferedRiderIds(orderId);
        List<NearbyRider> freshCandidates = candidates.stream()
                .filter(c -> !alreadyOffered.contains(c.riderId()))
                .toList();

        if (freshCandidates.isEmpty()) {
            return OfferOutcome.NO_ELIGIBLE_RIDER;
        }

        // 3. Batch pre-filter by capacity + active pending offers (preserves nearest-first order)
        List<UUID> candidateIds = freshCandidates.stream().map(NearbyRider::riderId).toList();
        Set<UUID> eligibleIds = dispatchRepository.findEligibleRiderIds(candidateIds);
        if (eligibleIds.isEmpty()) {
            return OfferOutcome.NO_ELIGIBLE_RIDER;
        }

        int attemptNumber = dispatchRepository.countOffersForOrder(orderId) + 1;
        Instant expiresAt = Instant.now().plusSeconds(offerTtlSeconds);
        boolean sawContention = false;

        // 4. Lock rider SECOND using SKIP LOCKED (deadlock-free)
        for (NearbyRider candidate : freshCandidates) {
            if (!eligibleIds.contains(candidate.riderId())) {
                continue;
            }

            Optional<LockedRider> lockedRiderOpt = dispatchRepository.tryLockRiderSkipLocked(candidate.riderId());
            if (lockedRiderOpt.isEmpty()) {
                sawContention = true;
                continue;
            }

            LockedRider rider = lockedRiderOpt.get();
            int pendingForRider = dispatchRepository.countActivePendingOffersForRider(rider.id());
            if (rider.activeOrderCount() + pendingForRider >= rider.capacity()) {
                continue;
            }

            Optional<UUID> inserted = dispatchRepository.insertOffer(
                    orderId,
                    rider.id(),
                    attemptNumber,
                    candidate.distanceMeters(),
                    expiresAt
            );

            if (inserted.isPresent()) {
                return OfferOutcome.OFFERED;
            }
        }

        return sawContention ? OfferOutcome.CONTENDED : OfferOutcome.NO_ELIGIBLE_RIDER;
    }

    @Transactional
    public AcceptOfferResponse acceptOffer(UUID riderId, UUID offerId, CurrentActor actor) {
        if (!actor.isAdmin() && !actor.id().equals(riderId)) {
            throw ApiException.forbidden("FORBIDDEN", "Riders can only accept their own offers");
        }

        OfferRecord initialOffer = dispatchRepository.findOfferById(offerId)
                .orElseThrow(() -> ApiException.notFound("OFFER_NOT_FOUND", "Dispatch offer not found"));

        if (!initialOffer.riderId().equals(riderId)) {
            throw ApiException.forbidden("FORBIDDEN", "Offer does not belong to this rider");
        }

        // Strict lock hierarchy: orders -> riders -> dispatch_offers
        LockedOrder order = dispatchRepository.lockOrderForUpdate(initialOffer.orderId())
                .orElseThrow(() -> ApiException.notFound("ORDER_NOT_FOUND", "Order not found"));

        LockedRider rider = dispatchRepository.lockRiderForUpdate(riderId)
                .orElseThrow(() -> ApiException.notFound("RIDER_NOT_FOUND", "Rider not found"));

        OfferRecord offer = dispatchRepository.lockOfferById(offerId)
                .orElseThrow(() -> ApiException.notFound("OFFER_NOT_FOUND", "Dispatch offer not found"));

        Instant now = Instant.now();

        if ("EXPIRED".equals(offer.status()) || ("PENDING".equals(offer.status()) && !offer.expiresAt().isAfter(now))) {
            throw ApiException.conflict("OFFER_EXPIRED", "Dispatch offer has expired");
        }
        if (!"PENDING".equals(offer.status())) {
            throw ApiException.conflict("OFFER_NOT_PENDING", "Dispatch offer is already " + offer.status());
        }
        if (order.status() != OrderStatus.READY) {
            throw ApiException.conflict("ORDER_NOT_READY", "Order is no longer READY for dispatch");
        }
        if (order.riderId() != null) {
            throw ApiException.conflict("ORDER_ALREADY_ASSIGNED", "Order has already been assigned to another rider");
        }
        if (rider.activeOrderCount() >= rider.capacity()) {
            throw ApiException.conflict("RIDER_AT_CAPACITY", "Rider has reached maximum order capacity");
        }

        int offerUpdated = dispatchRepository.markOfferAccepted(offerId, now);
        int orderUpdated = dispatchRepository.assignRiderToOrder(order.id(), riderId, now);
        int riderUpdated = dispatchRepository.incrementRiderActiveOrders(riderId, now);

        if (offerUpdated != 1 || orderUpdated != 1 || riderUpdated != 1) {
            throw ApiException.conflict("DISPATCH_RACE_LOST", "Offer could not be atomically accepted");
        }

        eventPublisher.publishEvent(new OrderAssignedEvent(order.id(), riderId, now));
        return new AcceptOfferResponse(offerId, order.id(), riderId, "ACCEPTED", now);
    }
}
