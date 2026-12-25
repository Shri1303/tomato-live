package com.tomato.live.support;

import com.tomato.live.order.PaymentStatus;
import com.tomato.live.support.SupportDtos.DelayClassification;
import com.tomato.live.support.SupportDtos.OrderDiagnosticSnapshot;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;

@Component
public class DelayClassifier {

    private static final long PAYMENT_THRESHOLD_MINUTES = 2;
    private static final long ACCEPT_THRESHOLD_MINUTES = 3;
    private static final long KITCHEN_PREP_THRESHOLD_MINUTES = 15;
    private static final long DISPATCH_WAIT_THRESHOLD_MINUTES = 2;
    private static final long PICKUP_THRESHOLD_MINUTES = 10;
    private static final long TRANSIT_THRESHOLD_MINUTES = 20;

    public DelayClassification classify(
            OrderDiagnosticSnapshot order,
            boolean riderOnline,
            Instant now
    ) {
        return switch (order.status()) {
            case DELIVERED -> new DelayClassification(
                    DelayReason.NONE, false, 0,
                    "Order delivered at " + order.deliveredAt()
            );

            case CANCELLED -> new DelayClassification(
                    DelayReason.ORDER_CANCELLED, true, 0,
                    "Order was cancelled" + (order.cancelReason() != null ? ": " + order.cancelReason() : "")
            );

            case PLACED -> classifyPlaced(order, now);
            case ACCEPTED -> classifyAccepted(order, now);
            case READY -> classifyReady(order, riderOnline, now);
            case PICKED_UP -> classifyPickedUp(order, riderOnline, now);
        };
    }

    private DelayClassification classifyPlaced(OrderDiagnosticSnapshot order, Instant now) {
        if (order.paymentStatus() != PaymentStatus.SUCCEEDED) {
            int mins = elapsedMinutes(order.placedAt(), now);
            boolean delayed = mins >= PAYMENT_THRESHOLD_MINUTES;
            return new DelayClassification(
                    delayed ? DelayReason.PAYMENT_PENDING : DelayReason.NONE,
                    delayed,
                    delayed ? mins : 0,
                    "Payment is " + order.paymentStatus() + " (" + mins + " min since placement)"
            );
        }

        Instant ref = order.paidAt() != null ? order.paidAt() : order.placedAt();
        int mins = elapsedMinutes(ref, now);
        boolean delayed = mins >= ACCEPT_THRESHOLD_MINUTES;
        return new DelayClassification(
                delayed ? DelayReason.RESTAURANT_CONFIRMATION_DELAY : DelayReason.NONE,
                delayed,
                delayed ? mins : 0,
                "Paid order awaiting restaurant confirmation for " + mins + " min"
        );
    }

    private DelayClassification classifyAccepted(OrderDiagnosticSnapshot order, Instant now) {
        Instant ref = order.acceptedAt() != null ? order.acceptedAt() : order.placedAt();
        int mins = elapsedMinutes(ref, now);
        boolean delayed = mins >= KITCHEN_PREP_THRESHOLD_MINUTES;
        return new DelayClassification(
                delayed ? DelayReason.KITCHEN_PREP_DELAY : DelayReason.NONE,
                delayed,
                delayed ? (mins - (int) KITCHEN_PREP_THRESHOLD_MINUTES) : 0,
                delayed
                        ? "Kitchen preparation exceeded SLA (" + mins + " min in ACCEPTED)"
                        : "Restaurant preparing food (" + mins + " min elapsed)"
        );
    }

    private DelayClassification classifyReady(
            OrderDiagnosticSnapshot order,
            boolean riderOnline,
            Instant now
    ) {
        Instant readyRef = order.readyAt() != null ? order.readyAt() : order.placedAt();
        int readyMins = elapsedMinutes(readyRef, now);

        if (order.riderId() == null) {
            if (order.expiredOffers() > 0) {
                return new DelayClassification(
                        DelayReason.DISPATCH_TIMEOUT_RETRIES,
                        true,
                        readyMins,
                        "Order READY for " + readyMins + " min with " + order.expiredOffers()
                                + " expired offer(s) across " + order.totalOfferAttempts() + " dispatch attempt(s)"
                );
            }
            if (readyMins >= DISPATCH_WAIT_THRESHOLD_MINUTES) {
                return new DelayClassification(
                        DelayReason.DISPATCH_NO_RIDER,
                        true,
                        readyMins,
                        "No available rider assigned after " + readyMins + " min in READY state"
                );
            }
            return new DelayClassification(
                    DelayReason.NONE, false, 0,
                    "Order is READY and actively searching for nearest available rider"
            );
        }

        if (!riderOnline) {
            return new DelayClassification(
                    DelayReason.RIDER_OFFLINE,
                    true,
                    readyMins,
                    "Assigned rider " + order.riderId() + " stopped sending location pings (>60s offline)"
            );
        }

        Instant assignedRef = order.riderAssignedAt() != null ? order.riderAssignedAt() : readyRef;
        int waitMins = elapsedMinutes(assignedRef, now);
        boolean delayed = waitMins >= PICKUP_THRESHOLD_MINUTES;
        return new DelayClassification(
                delayed ? DelayReason.PICKUP_DELAY : DelayReason.NONE,
                delayed,
                delayed ? (waitMins - (int) PICKUP_THRESHOLD_MINUTES) : 0,
                delayed
                        ? "Assigned rider has not picked up order after " + waitMins + " min"
                        : "Assigned rider en route to restaurant for pickup"
        );
    }

    private DelayClassification classifyPickedUp(
            OrderDiagnosticSnapshot order,
            boolean riderOnline,
            Instant now
    ) {
        Instant pickupRef = order.pickedUpAt() != null ? order.pickedUpAt() : order.placedAt();
        int transitMins = elapsedMinutes(pickupRef, now);

        if (!riderOnline) {
            return new DelayClassification(
                    DelayReason.RIDER_OFFLINE,
                    true,
                    transitMins,
                    "Assigned rider " + order.riderId() + " went offline mid-delivery (" + transitMins + " min since pickup)"
            );
        }

        boolean delayed = transitMins >= TRANSIT_THRESHOLD_MINUTES;
        return new DelayClassification(
                delayed ? DelayReason.TRANSIT_DELAY : DelayReason.NONE,
                delayed,
                delayed ? (transitMins - (int) TRANSIT_THRESHOLD_MINUTES) : 0,
                delayed
                        ? "Delivery transit time exceeded threshold (" + transitMins + " min since pickup)"
                        : "Order picked up and in transit (" + transitMins + " min elapsed)"
        );
    }

    private static int elapsedMinutes(Instant start, Instant now) {
        if (start == null || now.isBefore(start)) {
            return 0;
        }
        return (int) Duration.between(start, now).toMinutes();
    }
}
