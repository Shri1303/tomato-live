package com.tomato.live.dispatch;

import com.tomato.live.order.OrderEvents.OrderReadyEvent;
import com.tomato.live.order.OrderEvents.OrderStatusChangedEvent;
import com.tomato.live.order.OrderStatus;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

@Component
public class DispatchOrderEventListener {

    private final DispatchQueueService queueService;
    private final DispatchRepository dispatchRepository;

    public DispatchOrderEventListener(
            DispatchQueueService queueService,
            DispatchRepository dispatchRepository
    ) {
        this.queueService = queueService;
        this.dispatchRepository = dispatchRepository;
    }

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    public void onOrderReady(OrderReadyEvent event) {
        // Async handoff: HTTP request returns immediately while worker picks up from Redis
        queueService.enqueueImmediate(event.orderId());
    }

    @TransactionalEventListener(phase = TransactionPhase.BEFORE_COMMIT)
    public void onOrderCancelled(OrderStatusChangedEvent event) {
        if (event.toStatus() == OrderStatus.CANCELLED) {
            dispatchRepository.supersedePendingOffersForOrder(event.orderId());
        }
    }
}
