package com.tomato.live.tracking;

import com.tomato.live.dispatch.DispatchEvents.OrderAssignedEvent;
import com.tomato.live.location.LocationEvents.RiderLocationUpdatedEvent;
import com.tomato.live.order.OrderEvents.OrderStatusChangedEvent;
import com.tomato.live.order.OrderStatus;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

@Component
public class TrackingEventListener {

    private final TrackingService trackingService;

    public TrackingEventListener(TrackingService trackingService) {
        this.trackingService = trackingService;
    }

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    public void onOrderStatusChanged(OrderStatusChangedEvent event) {
        if (event.riderId() != null && (event.toStatus() == OrderStatus.DELIVERED || event.toStatus() == OrderStatus.CANCELLED)) {
            trackingService.markRiderOrderFinished(event.riderId(), event.orderId());
        }
        trackingService.publishOrderEvent(event.orderId(), "status_update", event.occurredAt());
    }

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    public void onOrderAssigned(OrderAssignedEvent event) {
        trackingService.markRiderOrderAssigned(event.riderId(), event.orderId());
        trackingService.publishOrderEvent(event.orderId(), "rider_assigned", event.assignedAt());
    }

    @EventListener
    public void onRiderLocationUpdated(RiderLocationUpdatedEvent event) {
        trackingService.publishRiderLocationUpdate(
                event.riderId(), event.lat(), event.lng(), event.updatedAt());
    }
}
