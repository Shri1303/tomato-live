package com.tomato.live.dispatch;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.tomato.live.common.config.TomatoProperties;
import com.tomato.live.dispatch.DispatchRepository.ActiveOrderLeg;
import com.tomato.live.dispatch.DispatchRepository.OrderDispatchContext;
import com.tomato.live.dispatch.DispatchRepository.SurgeCounts;
import com.tomato.live.location.LocationDtos.NearbyRider;
import com.tomato.live.tracking.EtaCalculator;
import org.springframework.stereotype.Service;

import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;

@Service
public class DispatchScoringService {

    public record SurgeMetrics(
            @JsonProperty("unassigned_ready_orders") int unassignedReadyOrders,
            @JsonProperty("available_online_riders") int availableOnlineRiders,
            @JsonProperty("active_batched_riders") int activeBatchedRiders,
            @JsonProperty("demand_supply_ratio") double demandSupplyRatio,
            @JsonProperty("surge_level") String surgeLevel,
            @JsonProperty("surge_multiplier") double surgeMultiplier,
            @JsonProperty("effective_search_radius_km") double effectiveSearchRadiusKm
    ) {}

    private record ScoredCandidate(NearbyRider rider, double effectiveScoreMeters) {}

    private record CachedSurge(SurgeMetrics metrics, long computedAtNanos) {}

    private static final long SURGE_CACHE_TTL_NANOS = 2_000_000_000L;

    private final DispatchRepository dispatchRepository;
    private final EtaCalculator etaCalculator;
    private final BatchingProperties batchingProps;
    private final double baseSearchRadiusKm;
    private volatile CachedSurge cachedSurge;

    public DispatchScoringService(
            DispatchRepository dispatchRepository,
            EtaCalculator etaCalculator,
            BatchingProperties batchingProps,
            TomatoProperties tomatoProperties
    ) {
        this.dispatchRepository = dispatchRepository;
        this.etaCalculator = etaCalculator;
        this.batchingProps = batchingProps;
        this.baseSearchRadiusKm = tomatoProperties.dispatch().searchRadiusKm();
    }

    public SurgeMetrics evaluateSurgeCached() {
        CachedSurge snap = this.cachedSurge;
        long now = System.nanoTime();
        if (snap != null && (now - snap.computedAtNanos()) < SURGE_CACHE_TTL_NANOS) {
            return snap.metrics();
        }
        SurgeMetrics fresh = evaluateSurge();
        this.cachedSurge = new CachedSurge(fresh, now);
        return fresh;
    }

    public SurgeMetrics evaluateSurge() {
        SurgeCounts counts = dispatchRepository.fetchSurgeCounts();
        int unassigned = counts.unassignedReady();
        int available = counts.availableRiders();
        int batched = counts.batchedRiders();

        double ratio = available == 0
                ? (unassigned > 0 ? unassigned : 0.0)
                : (double) unassigned / (double) available;

        String level;
        double multiplier;
        double effectiveRadius = baseSearchRadiusKm;

        if (ratio >= batchingProps.highSurgeDemandRatioThreshold()) {
            level = "HIGH_SURGE";
            multiplier = 1.5;
            effectiveRadius = baseSearchRadiusKm * batchingProps.surgeRadiusMultiplier();
        } else if (ratio >= batchingProps.surgeDemandRatioThreshold()) {
            level = "ELEVATED";
            multiplier = 1.25;
            effectiveRadius = baseSearchRadiusKm * Math.min(1.25, batchingProps.surgeRadiusMultiplier());
        } else {
            level = "NORMAL";
            multiplier = 1.0;
        }

        return new SurgeMetrics(
                unassigned,
                available,
                batched,
                Math.round(ratio * 100.0) / 100.0,
                level,
                multiplier,
                Math.round(effectiveRadius * 100.0) / 100.0
        );
    }

    public List<NearbyRider> rankCandidates(
            OrderDispatchContext order,
            List<NearbyRider> nearbyOnline,
            SurgeMetrics surge
    ) {
        if (!batchingProps.enabled() || nearbyOnline.size() <= 1) {
            return nearbyOnline;
        }

        List<UUID> candidateIds = nearbyOnline.stream().map(NearbyRider::riderId).toList();
        Map<UUID, List<ActiveOrderLeg>> activeLegsByRider = dispatchRepository
                .findActiveOrderLegsForRiders(candidateIds)
                .stream()
                .collect(Collectors.groupingBy(ActiveOrderLeg::riderId));

        // Fast path: all nearby candidates are idle -> preserve pure nearest-first order
        if (activeLegsByRider.isEmpty()) {
            return nearbyOnline;
        }

        boolean inSurge = surge.surgeMultiplier() > 1.0;
        double batchBonus = inSurge
                ? batchingProps.surgeBatchBonusMeters()
                : batchingProps.normalBatchBonusMeters();
        double mismatchPenalty = inSurge
                ? batchingProps.routeMismatchPenaltyMeters() * 0.5
                : batchingProps.routeMismatchPenaltyMeters();

        return nearbyOnline.stream()
                .map(candidate -> {
                    List<ActiveOrderLeg> legs = activeLegsByRider.get(candidate.riderId());
                    double score = scoreCandidate(order, candidate, legs, batchBonus, mismatchPenalty);
                    return new ScoredCandidate(candidate, score);
                })
                .sorted(Comparator.comparingDouble(ScoredCandidate::effectiveScoreMeters)
                        .thenComparingDouble(sc -> sc.rider().distanceMeters()))
                .map(ScoredCandidate::rider)
                .toList();
    }

    private double scoreCandidate(
            OrderDispatchContext order,
            NearbyRider candidate,
            List<ActiveOrderLeg> activeLegs,
            double batchBonus,
            double mismatchPenalty
    ) {
        if (activeLegs == null || activeLegs.isEmpty()) {
            return candidate.distanceMeters();
        }

        boolean routeCompatible = activeLegs.stream().anyMatch(leg -> isRouteCompatible(order, leg));
        if (routeCompatible) {
            return Math.max(0.0, candidate.distanceMeters() - batchBonus);
        }
        return candidate.distanceMeters() + mismatchPenalty;
    }

    private boolean isRouteCompatible(OrderDispatchContext newOrder, ActiveOrderLeg existingLeg) {
        double pickupDetour = newOrder.restaurantId().equals(existingLeg.restaurantId())
                ? 0.0
                : etaCalculator.haversineMeters(
                        existingLeg.restaurantLat(), existingLeg.restaurantLng(),
                        newOrder.restaurantLat(), newOrder.restaurantLng());

        if (pickupDetour > batchingProps.maxPickupDetourMeters()) {
            return false;
        }

        double dropoffSeparation = etaCalculator.haversineMeters(
                existingLeg.deliveryLat(), existingLeg.deliveryLng(),
                newOrder.deliveryLat(), newOrder.deliveryLng());

        return dropoffSeparation <= batchingProps.maxDropoffSeparationMeters();
    }
}
