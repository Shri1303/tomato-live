package com.tomato.live.dispatch;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "tomato.batching")
public record BatchingProperties(
        boolean enabled,
        double maxPickupDetourMeters,
        double maxDropoffSeparationMeters,
        double normalBatchBonusMeters,
        double surgeBatchBonusMeters,
        double routeMismatchPenaltyMeters,
        double surgeDemandRatioThreshold,
        double highSurgeDemandRatioThreshold,
        double surgeRadiusMultiplier
) {
    public BatchingProperties {
        if (maxPickupDetourMeters <= 0) maxPickupDetourMeters = 400.0;
        if (maxDropoffSeparationMeters <= 0) maxDropoffSeparationMeters = 1500.0;
        if (normalBatchBonusMeters <= 0) normalBatchBonusMeters = 600.0;
        if (surgeBatchBonusMeters <= 0) surgeBatchBonusMeters = 1000.0;
        if (routeMismatchPenaltyMeters <= 0) routeMismatchPenaltyMeters = 1500.0;
        if (surgeDemandRatioThreshold <= 0) surgeDemandRatioThreshold = 1.2;
        if (highSurgeDemandRatioThreshold <= 0) highSurgeDemandRatioThreshold = 2.0;
        if (surgeRadiusMultiplier <= 1.0) surgeRadiusMultiplier = 1.5;
    }
}
