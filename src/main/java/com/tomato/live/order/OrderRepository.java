package com.tomato.live.order;

import com.tomato.live.auth.Role;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import java.math.BigDecimal;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.Optional;
import java.util.UUID;

@Repository
public class OrderRepository {

    public record RestaurantLocation(UUID id, double lat, double lng) {}

    public record OrderWithRestaurant(OrderRecord order, double restaurantLat, double restaurantLng) {}

    public record OrderRecord(
            UUID id,
            UUID customerId,
            UUID restaurantId,
            UUID riderId,
            OrderStatus status,
            PaymentStatus paymentStatus,
            BigDecimal total,
            String itemsJson,
            double deliveryLat,
            double deliveryLng,
            String deliveryAddress,
            String idempotencyKey,
            Instant placedAt,
            Instant paidAt,
            Instant acceptedAt,
            Instant readyAt,
            Instant pickedUpAt,
            Instant deliveredAt,
            Instant cancelledAt
    ) {}

    private static final String ORDER_COLUMNS = """
            id, customer_id, restaurant_id, rider_id, status, payment_status,
            total, items::text AS items_json, delivery_lat, delivery_lng, delivery_address,
            idempotency_key, placed_at, paid_at, accepted_at, ready_at,
            picked_up_at, delivered_at, cancelled_at
            """;

    private static final String PREFIXED_ORDER_COLUMNS = """
            o.id, o.customer_id, o.restaurant_id, o.rider_id, o.status, o.payment_status,
            o.total, o.items::text AS items_json, o.delivery_lat, o.delivery_lng, o.delivery_address,
            o.idempotency_key, o.placed_at, o.paid_at, o.accepted_at, o.ready_at,
            o.picked_up_at, o.delivered_at, o.cancelled_at
            """;

    private static final RowMapper<OrderRecord> ORDER_ROW_MAPPER = OrderRepository::mapOrderRow;

    private final JdbcClient jdbcClient;

    public OrderRepository(JdbcClient jdbcClient) {
        this.jdbcClient = jdbcClient;
    }

    public Optional<RestaurantLocation> findRestaurantLocation(UUID restaurantId) {
        return jdbcClient.sql("SELECT id, lat, lng FROM restaurants WHERE id = :id")
                .param("id", restaurantId)
                .query((rs, rowNum) -> new RestaurantLocation(
                        rs.getObject("id", UUID.class),
                        rs.getDouble("lat"),
                        rs.getDouble("lng")))
                .optional();
    }

    public Optional<OrderRecord> insertOrderIdempotent(
            UUID customerId,
            UUID restaurantId,
            BigDecimal total,
            String itemsJson,
            double deliveryLat,
            double deliveryLng,
            String deliveryAddress,
            String idempotencyKey
    ) {
        return jdbcClient.sql("""
                INSERT INTO orders (
                    customer_id, restaurant_id, status, payment_status,
                    total, items, delivery_lat, delivery_lng, delivery_address, idempotency_key
                )
                VALUES (
                    :customerId, :restaurantId, 'PLACED', 'PENDING',
                    :total, CAST(:items AS jsonb), :deliveryLat, :deliveryLng, :deliveryAddress, :idempotencyKey
                )
                ON CONFLICT (customer_id, idempotency_key) DO NOTHING
                RETURNING """ + " " + ORDER_COLUMNS)
                .param("customerId", customerId)
                .param("restaurantId", restaurantId)
                .param("total", total)
                .param("items", itemsJson)
                .param("deliveryLat", deliveryLat)
                .param("deliveryLng", deliveryLng)
                .param("deliveryAddress", deliveryAddress)
                .param("idempotencyKey", idempotencyKey)
                .query(ORDER_ROW_MAPPER)
                .optional();
    }

    public Optional<OrderRecord> findByCustomerAndIdempotencyKey(UUID customerId, String idempotencyKey) {
        return jdbcClient.sql("SELECT " + ORDER_COLUMNS + """
                FROM orders
                WHERE customer_id = :customerId AND idempotency_key = :idempotencyKey
                """)
                .param("customerId", customerId)
                .param("idempotencyKey", idempotencyKey)
                .query(ORDER_ROW_MAPPER)
                .optional();
    }

    public Optional<OrderRecord> findById(UUID orderId) {
        return jdbcClient.sql("SELECT " + ORDER_COLUMNS + " FROM orders WHERE id = :id")
                .param("id", orderId)
                .query(ORDER_ROW_MAPPER)
                .optional();
    }

    public Optional<OrderRecord> findByIdForUpdate(UUID orderId) {
        return jdbcClient.sql("SELECT " + ORDER_COLUMNS + " FROM orders WHERE id = :id FOR NO KEY UPDATE")
                .param("id", orderId)
                .query(ORDER_ROW_MAPPER)
                .optional();
    }

    public Optional<OrderWithRestaurant> findByIdWithRestaurantForUpdate(UUID orderId) {
        return jdbcClient.sql("SELECT " + PREFIXED_ORDER_COLUMNS + """
                , r.lat AS restaurant_lat, r.lng AS restaurant_lng
                FROM orders o
                JOIN restaurants r ON r.id = o.restaurant_id
                WHERE o.id = :id
                FOR NO KEY UPDATE OF o
                """)
                .param("id", orderId)
                .query((rs, rowNum) -> new OrderWithRestaurant(
                        mapOrderRow(rs, rowNum),
                        rs.getDouble("restaurant_lat"),
                        rs.getDouble("restaurant_lng")))
                .optional();
    }

    public OrderRecord updateStatus(UUID orderId, OrderStatus target, String cancelReason, Instant now) {
        String timestampColumn = switch (target) {
            case ACCEPTED -> ", accepted_at = :now";
            case READY -> ", ready_at = :now";
            case PICKED_UP -> ", picked_up_at = :now";
            case DELIVERED -> ", delivered_at = :now";
            case CANCELLED -> ", cancelled_at = :now, cancel_reason = :reason";
            case PLACED -> "";
        };

        var spec = jdbcClient.sql("""
                UPDATE orders
                SET status = :status,
                    updated_at = :now,
                    version = version + 1
                """ + timestampColumn + """
                
                WHERE id = :id
                RETURNING """ + " " + ORDER_COLUMNS)
                .param("status", target.name())
                .param("now", OffsetDateTime.ofInstant(now, java.time.ZoneOffset.UTC))
                .param("id", orderId);

        if (target == OrderStatus.CANCELLED) {
            spec = spec.param("reason", cancelReason);
        }
        return spec.query(ORDER_ROW_MAPPER).single();
    }

    public void markPaymentSucceeded(UUID orderId, Instant paidAt) {
        jdbcClient.sql("""
                UPDATE orders
                SET payment_status = 'SUCCEEDED',
                    paid_at = COALESCE(paid_at, :paidAt),
                    updated_at = :paidAt,
                    version = version + 1
                WHERE id = :id AND payment_status <> 'SUCCEEDED'
                """)
                .param("paidAt", OffsetDateTime.ofInstant(paidAt, java.time.ZoneOffset.UTC))
                .param("id", orderId)
                .update();
    }

    public void markPaymentFailed(UUID orderId, Instant now) {
        jdbcClient.sql("""
                UPDATE orders
                SET payment_status = 'FAILED',
                    updated_at = :now,
                    version = version + 1
                WHERE id = :id AND payment_status = 'PENDING'
                """)
                .param("now", OffsetDateTime.ofInstant(now, java.time.ZoneOffset.UTC))
                .param("id", orderId)
                .update();
    }

    public void decrementRiderActiveOrders(UUID riderId) {
        jdbcClient.sql("""
                UPDATE riders
                SET active_order_count = active_order_count - 1,
                    updated_at = NOW()
                WHERE id = :riderId AND active_order_count > 0
                """)
                .param("riderId", riderId)
                .update();
    }

    public void appendStatusEvent(
            UUID orderId,
            OrderStatus fromStatus,
            OrderStatus toStatus,
            UUID actorId,
            Role actorRole,
            String reason
    ) {
        jdbcClient.sql("""
                INSERT INTO order_status_events (order_id, from_status, to_status, actor_id, actor_role, reason)
                VALUES (:orderId, :fromStatus, :toStatus, :actorId, :actorRole, :reason)
                """)
                .param("orderId", orderId)
                .param("fromStatus", fromStatus != null ? fromStatus.name() : null)
                .param("toStatus", toStatus.name())
                .param("actorId", actorId)
                .param("actorRole", actorRole != null ? actorRole.name() : null)
                .param("reason", reason)
                .update();
    }

    public boolean riderHasOfferForOrder(UUID riderId, UUID orderId) {
        Boolean exists = jdbcClient.sql("""
                SELECT EXISTS(
                    SELECT 1 FROM dispatch_offers
                    WHERE rider_id = :riderId AND order_id = :orderId
                )
                """)
                .param("riderId", riderId)
                .param("orderId", orderId)
                .query(Boolean.class)
                .single();
        return Boolean.TRUE.equals(exists);
    }

    private static OrderRecord mapOrderRow(ResultSet rs, int rowNum) throws SQLException {
        return new OrderRecord(
                rs.getObject("id", UUID.class),
                rs.getObject("customer_id", UUID.class),
                rs.getObject("restaurant_id", UUID.class),
                rs.getObject("rider_id", UUID.class),
                OrderStatus.valueOf(rs.getString("status")),
                PaymentStatus.valueOf(rs.getString("payment_status")),
                rs.getBigDecimal("total"),
                rs.getString("items_json"),
                rs.getDouble("delivery_lat"),
                rs.getDouble("delivery_lng"),
                rs.getString("delivery_address"),
                rs.getString("idempotency_key"),
                toInstant(rs, "placed_at"),
                toInstant(rs, "paid_at"),
                toInstant(rs, "accepted_at"),
                toInstant(rs, "ready_at"),
                toInstant(rs, "picked_up_at"),
                toInstant(rs, "delivered_at"),
                toInstant(rs, "cancelled_at")
        );
    }

    private static Instant toInstant(ResultSet rs, String column) throws SQLException {
        OffsetDateTime odt = rs.getObject(column, OffsetDateTime.class);
        return odt != null ? odt.toInstant() : null;
    }
}
