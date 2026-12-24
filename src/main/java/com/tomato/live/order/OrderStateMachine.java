package com.tomato.live.order;

import com.tomato.live.auth.CurrentActor;
import com.tomato.live.auth.Role;
import com.tomato.live.common.error.ApiException;
import com.tomato.live.order.OrderRepository.OrderRecord;
import org.springframework.stereotype.Component;

import java.util.EnumMap;
import java.util.EnumSet;
import java.util.Map;
import java.util.Set;

@Component
public class OrderStateMachine {

    private static final Map<OrderStatus, Set<OrderStatus>> ALLOWED_TRANSITIONS = new EnumMap<>(OrderStatus.class);

    static {
        ALLOWED_TRANSITIONS.put(OrderStatus.PLACED, EnumSet.of(OrderStatus.ACCEPTED, OrderStatus.CANCELLED));
        ALLOWED_TRANSITIONS.put(OrderStatus.ACCEPTED, EnumSet.of(OrderStatus.READY, OrderStatus.CANCELLED));
        ALLOWED_TRANSITIONS.put(OrderStatus.READY, EnumSet.of(OrderStatus.PICKED_UP, OrderStatus.CANCELLED));
        ALLOWED_TRANSITIONS.put(OrderStatus.PICKED_UP, EnumSet.of(OrderStatus.DELIVERED));
        ALLOWED_TRANSITIONS.put(OrderStatus.DELIVERED, EnumSet.noneOf(OrderStatus.class));
        ALLOWED_TRANSITIONS.put(OrderStatus.CANCELLED, EnumSet.noneOf(OrderStatus.class));
    }

    public void validateTransition(OrderRecord order, OrderStatus target, CurrentActor actor) {
        OrderStatus current = order.status();
        Set<OrderStatus> allowed = ALLOWED_TRANSITIONS.getOrDefault(current, EnumSet.noneOf(OrderStatus.class));

        if (!allowed.contains(target)) {
            throw ApiException.conflict(
                    "ILLEGAL_STATUS_TRANSITION",
                    "Cannot transition order from " + current + " to " + target
            );
        }

        switch (target) {
            case ACCEPTED -> {
                requireRestaurantOwnerOrAdmin(order, actor);
                if (order.paymentStatus() != PaymentStatus.SUCCEEDED) {
                    throw ApiException.conflict(
                            "PAYMENT_REQUIRED",
                            "Order cannot be accepted before payment succeeds"
                    );
                }
            }
            case READY -> requireRestaurantOwnerOrAdmin(order, actor);
            case PICKED_UP, DELIVERED -> {
                requireAssignedRiderOrAdmin(order, actor);
                if (order.riderId() == null) {
                    throw ApiException.conflict(
                            "RIDER_NOT_ASSIGNED",
                            "Order must have an assigned rider before moving to " + target
                    );
                }
            }
            case CANCELLED -> validateCancellationPermission(order, actor);
            case PLACED -> throw ApiException.conflict(
                    "ILLEGAL_STATUS_TRANSITION",
                    "Cannot transition back to PLACED"
            );
        }
    }

    private void requireRestaurantOwnerOrAdmin(OrderRecord order, CurrentActor actor) {
        if (actor.isAdmin()) {
            return;
        }
        if (actor.role() != Role.RESTAURANT || !order.restaurantId().equals(actor.id())) {
            throw ApiException.forbidden(
                    "FORBIDDEN",
                    "Only the order's restaurant or an admin can perform this transition"
            );
        }
    }

    private void requireAssignedRiderOrAdmin(OrderRecord order, CurrentActor actor) {
        if (actor.isAdmin()) {
            return;
        }
        if (actor.role() != Role.RIDER || order.riderId() == null || !order.riderId().equals(actor.id())) {
            throw ApiException.forbidden(
                    "FORBIDDEN",
                    "Only the assigned rider or an admin can perform this transition"
            );
        }
    }

    private void validateCancellationPermission(OrderRecord order, CurrentActor actor) {
        if (actor.isAdmin()) {
            return;
        }
        if (actor.role() == Role.RESTAURANT && order.restaurantId().equals(actor.id())) {
            return;
        }
        if (actor.role() == Role.CUSTOMER && order.customerId().equals(actor.id())) {
            if (order.status() == OrderStatus.READY) {
                throw ApiException.conflict(
                        "CANCELLATION_NOT_ALLOWED",
                        "Customers cannot cancel an order once food is READY"
                );
            }
            return;
        }
        throw ApiException.forbidden("FORBIDDEN", "You are not allowed to cancel this order");
    }
}
