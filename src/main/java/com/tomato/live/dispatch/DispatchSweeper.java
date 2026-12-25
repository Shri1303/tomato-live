package com.tomato.live.dispatch;

import com.tomato.live.location.RiderLocationService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.UUID;

@Component
public class DispatchSweeper {

    private static final Logger log = LoggerFactory.getLogger(DispatchSweeper.class);

    private final DispatchRepository dispatchRepository;
    private final DispatchQueueService queueService;
    private final RiderLocationService locationService;

    public DispatchSweeper(
            DispatchRepository dispatchRepository,
            DispatchQueueService queueService,
            RiderLocationService locationService
    ) {
        this.dispatchRepository = dispatchRepository;
        this.queueService = queueService;
        this.locationService = locationService;
    }

    @Scheduled(fixedDelayString = "${tomato.dispatch.sweeper-interval-ms:2000}")
    public void sweep() {
        try {
            // 1. Expire timed-out offers (> 30s) and re-dispatch to the next nearest rider
            List<UUID> expiredOrderIds = dispatchRepository.expireDueOffers(100);
            for (UUID orderId : expiredOrderIds) {
                queueService.enqueueImmediate(orderId);
            }

            // 2. Promote delayed retry orders whose backoff elapsed
            queueService.promoteDueRetries(100);

            // 3. Reconcile riders silent for > 60s to OFFLINE
            locationService.sweepOfflineRiders();

            // 4. Crash-recovery safety net for unassigned READY orders with no pending offer
            List<UUID> orphaned = dispatchRepository.findUnassignedReadyOrdersWithoutPendingOffer(50);
            for (UUID orderId : orphaned) {
                if (!queueService.isScheduledForRetry(orderId)) {
                    queueService.enqueueImmediate(orderId);
                }
            }
        } catch (Exception ex) {
            log.warn("Dispatch sweeper cycle encountered an error: {}", ex.getMessage());
        }
    }
}
