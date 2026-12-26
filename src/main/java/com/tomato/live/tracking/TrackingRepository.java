package com.tomato.live.tracking;

import com.tomato.live.order.OrderStatus;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Repository
public class TrackingRepository {

    public record ActiveRiderOrder(UUID riderId, UUID orderId) {}

    public record OrderTrackingContext(
            UUID orderId,
            UUID customerId,
            UUID restaurantId,
            UUID riderId,
            OrderStatus status,
            double restaurantLat,
            double restaurantLng,
            double deliveryLat,
            double deliveryLng
    ) {}

    private static final RowMapper<OrderTrackingContext> MAPPER = TrackingRepository::mapRow;

    private final JdbcClient jdbcClient;

    public TrackingRepository(JdbcClient jdbcClient) {
        this.jdbcClient = jdbcClient;
    }

    public Optional<OrderTrackingContext> findOrderTrackingContext(UUID orderId) {
        return jdbcClient.sql("""
                SELECT o.id, o.customer_id, o.restaurant_id, o.rider_id, o.status,
                       r.lat AS restaurant_lat, r.lng AS restaurant_lng,
                       o.delivery_lat, o.delivery_lng
                FROM orders o
                JOIN restaurants r ON r.id = o.restaurant_id
                WHERE o.id = :orderId
                """)
                .param("orderId", orderId)
                .query(MAPPER)
                .optional();
    }

    public List<OrderTrackingContext> findActiveOrdersForRider(UUID riderId) {
        return jdbcClient.sql("""
                SELECT o.id, o.customer_id, o.restaurant_id, o.rider_id, o.status,
                       r.lat AS restaurant_lat, r.lng AS restaurant_lng,
                       o.delivery_lat, o.delivery_lng
                FROM orders o
                JOIN restaurants r ON r.id = o.restaurant_id
                WHERE o.rider_id = :riderId
                  AND o.status IN ('READY', 'PICKED_UP')
                """)
                .param("riderId", riderId)
                .query(MAPPER)
                .list();
    }

    public List<ActiveRiderOrder> findAllActiveRiderOrders() {
        return jdbcClient.sql("""
                SELECT rider_id, id AS order_id
                FROM orders
                WHERE rider_id IS NOT NULL
                  AND status IN ('READY', 'PICKED_UP')
                """)
                .query((rs, rowNum) -> new ActiveRiderOrder(
                        rs.getObject("rider_id", UUID.class),
                        rs.getObject("order_id", UUID.class)
                ))
                .list();
    }

    private static OrderTrackingContext mapRow(ResultSet rs, int rowNum) throws SQLException {
        return new OrderTrackingContext(
                rs.getObject("id", UUID.class),
                rs.getObject("customer_id", UUID.class),
                rs.getObject("restaurant_id", UUID.class),
                rs.getObject("rider_id", UUID.class),
                OrderStatus.valueOf(rs.getString("status")),
                rs.getDouble("restaurant_lat"),
                rs.getDouble("restaurant_lng"),
                rs.getDouble("delivery_lat"),
                rs.getDouble("delivery_lng")
        );
    }
}
