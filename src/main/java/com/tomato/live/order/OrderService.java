package com.tomato.live.order;

import com.tomato.live.auth.CurrentActor;
import com.tomato.live.auth.Role;
import com.tomato.live.common.error.ApiException;
import com.tomato.live.order.OrderDtos.CreateOrderRequest;
import com.tomato.live.order.OrderDtos.CreateOrderResult;
import com.tomato.live.order.OrderDtos.OrderItem;
import com.tomato.live.order.OrderDtos.OrderResponse;
import com.tomato.live.order.OrderDtos.UpdateStatusRequest;
import com.tomato.live.order.OrderEvents.OrderReadyEvent;
import com.tomato.live.order.OrderEvents.OrderStatusChangedEvent;
import com.tomato.live.order.OrderRepository.OrderRecord;
import com.tomato.live.order.OrderRepository.RestaurantLocation;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Service
public class OrderService {

    private static final TypeReference<List<OrderItem>> ORDER_ITEMS_TYPE = new TypeReference<>() {};

    private final OrderRepository orderRepository;
    private final OrderStateMachine stateMachine;
    private final ObjectMapper objectMapper;
    private final ApplicationEventPublisher eventPublisher;

    public OrderService(
            OrderRepository orderRepository,
            OrderStateMachine stateMachine,
            ObjectMapper objectMapper,
            ApplicationEventPublisher eventPublisher
    ) {
        this.orderRepository = orderRepository;
        this.stateMachine = stateMachine;
        this.objectMapper = objectMapper;
        this.eventPublisher = eventPublisher;
    }

    @Transactional
    public CreateOrderResult createOrder(CreateOrderRequest request, String idempotencyKey, CurrentActor actor) {
        if (idempotencyKey == null || idempotencyKey.isBlank()) {
            throw ApiException.badRequest("MISSING_IDEMPOTENCY_KEY", "Idempotency-Key header is required");
        }
        if (actor.role() != Role.CUSTOMER && !actor.isAdmin()) {
            throw ApiException.forbidden("FORBIDDEN", "Only customers can place orders");
        }

        String trimmedKey = idempotencyKey.trim();

        // Fast path for sequential retries
        Optional<OrderRecord> existing = orderRepository.findByCustomerAndIdempotencyKey(actor.id(), trimmedKey);
        if (existing.isPresent()) {
            return new CreateOrderResult(toResponse(existing.get()), false);
        }

        RestaurantLocation restaurant = orderRepository.findRestaurantLocation(request.restaurantId())
                .orElseThrow(() -> ApiException.notFound("RESTAURANT_NOT_FOUND", "Restaurant not found"));

        List<OrderItem> items = request.items() != null ? request.items() : List.of();
        BigDecimal total = resolveTotal(request.total(), items);

        double deliveryLat = resolveLat(request, restaurant);
        double deliveryLng = resolveLng(request, restaurant);
        String itemsJson = objectMapper.writeValueAsString(items);

        Optional<UUID> insertedId = orderRepository.insertOrderIdempotent(
                actor.id(),
                restaurant.id(),
                total,
                itemsJson,
                deliveryLat,
                deliveryLng,
                request.deliveryAddress(),
                trimmedKey
        );

        if (insertedId.isPresent()) {
            UUID orderId = insertedId.get();
            orderRepository.appendStatusEvent(orderId, null, OrderStatus.PLACED, actor.id(), actor.role(), null);
            OrderRecord created = orderRepository.findById(orderId)
                    .orElseThrow(() -> new IllegalStateException("Inserted order not found: " + orderId));
            return new CreateOrderResult(toResponse(created), true);
        }

        // Concurrent duplicate raced ahead and committed first
        OrderRecord winner = orderRepository.findByCustomerAndIdempotencyKey(actor.id(), trimmedKey)
                .orElseThrow(() -> new IllegalStateException("Idempotent order missing after conflict"));
        return new CreateOrderResult(toResponse(winner), false);
    }

    @Transactional(readOnly = true)
    public OrderResponse getOrder(UUID orderId, CurrentActor actor) {
        OrderRecord order = orderRepository.findById(orderId)
                .orElseThrow(() -> ApiException.notFound("ORDER_NOT_FOUND", "Order not found"));

        if (!canViewOrder(order, actor)) {
            throw ApiException.forbidden("FORBIDDEN", "You do not have access to this order");
        }
        return toResponse(order);
    }

    @Transactional
    public OrderResponse transitionStatus(UUID orderId, UpdateStatusRequest request, CurrentActor actor) {
        OrderRecord order = orderRepository.findByIdForUpdate(orderId)
                .orElseThrow(() -> ApiException.notFound("ORDER_NOT_FOUND", "Order not found"));

        OrderStatus previous = order.status();
        OrderStatus target = request.status();

        stateMachine.validateTransition(order, target, actor);

        Instant now = Instant.now();
        orderRepository.updateStatus(orderId, target, request.reason(), now);
        orderRepository.appendStatusEvent(orderId, previous, target, actor.id(), actor.role(), request.reason());

        // Free rider capacity on terminal transitions if a rider was assigned
        if ((target == OrderStatus.DELIVERED || target == OrderStatus.CANCELLED) && order.riderId() != null) {
            orderRepository.decrementRiderActiveOrders(order.riderId());
        }

        eventPublisher.publishEvent(new OrderStatusChangedEvent(orderId, previous, target, order.riderId(), now));

        if (target == OrderStatus.READY) {
            RestaurantLocation restaurant = orderRepository.findRestaurantLocation(order.restaurantId())
                    .orElseThrow(() -> new IllegalStateException("Restaurant missing for order " + orderId));
            eventPublisher.publishEvent(new OrderReadyEvent(
                    orderId, restaurant.id(), restaurant.lat(), restaurant.lng(), now));
        }

        OrderRecord updated = orderRepository.findById(orderId)
                .orElseThrow(() -> new IllegalStateException("Order vanished after update: " + orderId));
        return toResponse(updated);
    }

    private boolean canViewOrder(OrderRecord order, CurrentActor actor) {
        if (actor.isAdmin()) {
            return true;
        }
        return switch (actor.role()) {
            case CUSTOMER -> order.customerId().equals(actor.id());
            case RESTAURANT -> order.restaurantId().equals(actor.id());
            case RIDER -> actor.id().equals(order.riderId())
                    || orderRepository.riderHasOfferForOrder(actor.id(), order.id());
            case ADMIN -> true;
        };
    }

    private BigDecimal resolveTotal(BigDecimal explicitTotal, List<OrderItem> items) {
        if (explicitTotal != null) {
            return explicitTotal.setScale(2, RoundingMode.HALF_UP);
        }
        if (items.isEmpty()) {
            throw ApiException.badRequest("INVALID_ORDER_TOTAL", "Provide either items or a non-negative total");
        }
        BigDecimal computed = items.stream()
                .map(i -> i.price().multiply(BigDecimal.valueOf(i.quantity())))
                .reduce(BigDecimal.ZERO, BigDecimal::add);
        return computed.setScale(2, RoundingMode.HALF_UP);
    }

    private double resolveLat(CreateOrderRequest request, RestaurantLocation restaurant) {
        if (request.deliveryLat() != null) {
            return request.deliveryLat();
        }
        if (request.delivery() != null && request.delivery().lat() != null) {
            return request.delivery().lat();
        }
        return restaurant.lat();
    }

    private double resolveLng(CreateOrderRequest request, RestaurantLocation restaurant) {
        if (request.deliveryLng() != null) {
            return request.deliveryLng();
        }
        if (request.delivery() != null && request.delivery().lng() != null) {
            return request.delivery().lng();
        }
        return restaurant.lng();
    }

    private OrderResponse toResponse(OrderRecord record) {
        List<OrderItem> items = (record.itemsJson() == null || record.itemsJson().isBlank())
                ? List.of()
                : objectMapper.readValue(record.itemsJson(), ORDER_ITEMS_TYPE);

        return new OrderResponse(
                record.id(),
                record.status(),
                record.total(),
                record.paymentStatus(),
                record.customerId(),
                record.restaurantId(),
                record.riderId(),
                items,
                record.deliveryLat(),
                record.deliveryLng(),
                record.deliveryAddress(),
                record.placedAt(),
                record.paidAt(),
                record.acceptedAt(),
                record.readyAt(),
                record.pickedUpAt(),
                record.deliveredAt(),
                record.cancelledAt()
        );
    }
}
