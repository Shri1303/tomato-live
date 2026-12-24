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

    public Optional<UUID> insertOrderIdempotent(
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
                RETURNING id
                """)
                .param("customerId", customerId)
                .param("restaurantId", restaurantId)
                .param("total", total)
                .param("items", itemsJson)
                .param("deliveryLat", deliveryLat)
                .param("deliveryLng", deliveryLng)
                .param("deliveryAddress", deliveryAddress)
                .param("idempotencyKey", idempotencyKey)
                .query(UUID.class)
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
        return jdbcClient.sql("SELECT " + ORDER_COLUMNS + " FROM orders WHERE id = :id FOR UPDATE")
                .param("id", orderId)
                .query(ORDER_ROW_MAPPER)
                .optional();
    }

    public void updateStatus(UUID orderId, OrderStatus target, String cancelReason, Instant now) {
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
                """)
                .param("status", target.name())
                .param("now", OffsetDateTime.ofInstant(now, java.time.ZoneOffset.UTC))
                .param("id", orderId);

        if (target == OrderStatus.CANCELLED) {
            spec = spec.param("reason", cancelReason);
        }
        spec.update();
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
        // Lock rider row after orders row (consistent orders -> riders lock order)
        jdbcClient.sql("SELECT id FROM riders WHERE id = :riderId FOR UPDATE")
                .param("riderId", riderId)
                .query(UUID.class)
                .optional();

        jdbcClient.sql("""
                UPDATE riders
                SET active_order_count = GREATEST(active_order_count - 1, 0),
                    updated_at = NOW()
                WHERE id = :riderId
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
        Integer count = jdbcClient.sql("""
                SELECT COUNT(1) FROM dispatch_offers
                WHERE rider_id = :riderId AND order_id = :orderId
                """)
                .param("riderId", riderId)
                .param("orderId", orderId)
                .query(Integer.class)
                .single();
        return count != null && count > 0;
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
