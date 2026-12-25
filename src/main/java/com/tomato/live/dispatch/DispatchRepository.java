package com.tomato.live.dispatch;

import com.tomato.live.dispatch.DispatchDtos.RiderOfferItem;
import com.tomato.live.order.OrderStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

@Repository
public class DispatchRepository {

    public record OrderDispatchContext(
            UUID orderId,
            UUID restaurantId,
            OrderStatus status,
            UUID riderId,
            double restaurantLat,
            double restaurantLng,
            double deliveryLat,
            double deliveryLng
    ) {}

    public record ActiveOrderLeg(
            UUID riderId,
            UUID orderId,
            UUID restaurantId,
            double restaurantLat,
            double restaurantLng,
            double deliveryLat,
            double deliveryLng
    ) {}

    public record LockedOrder(UUID id, OrderStatus status, UUID riderId) {}

    public record LockedRider(UUID id, int capacity, int activeOrderCount) {}

    public record OfferRecord(
            UUID id,
            UUID orderId,
            UUID riderId,
            String status,
            Instant expiresAt
    ) {}

    private final JdbcClient jdbcClient;

    public DispatchRepository(JdbcClient jdbcClient) {
        this.jdbcClient = jdbcClient;
    }

    public Optional<OrderDispatchContext> findOrderDispatchContext(UUID orderId) {
        return jdbcClient.sql("""
                SELECT o.id, o.restaurant_id, o.status, o.rider_id,
                       r.lat AS restaurant_lat, r.lng AS restaurant_lng,
                       o.delivery_lat, o.delivery_lng
                FROM orders o
                JOIN restaurants r ON r.id = o.restaurant_id
                WHERE o.id = :orderId
                """)
                .param("orderId", orderId)
                .query((rs, rowNum) -> new OrderDispatchContext(
                        rs.getObject("id", UUID.class),
                        rs.getObject("restaurant_id", UUID.class),
                        OrderStatus.valueOf(rs.getString("status")),
                        rs.getObject("rider_id", UUID.class),
                        rs.getDouble("restaurant_lat"),
                        rs.getDouble("restaurant_lng"),
                        rs.getDouble("delivery_lat"),
                        rs.getDouble("delivery_lng")
                ))
                .optional();
    }

    public Optional<LockedOrder> lockOrderForUpdate(UUID orderId) {
        return jdbcClient.sql("""
                SELECT id, status, rider_id
                FROM orders
                WHERE id = :orderId
                FOR UPDATE
                """)
                .param("orderId", orderId)
                .query((rs, rowNum) -> new LockedOrder(
                        rs.getObject("id", UUID.class),
                        OrderStatus.valueOf(rs.getString("status")),
                        rs.getObject("rider_id", UUID.class)
                ))
                .optional();
    }

    public Optional<LockedRider> tryLockRiderSkipLocked(UUID riderId) {
        return jdbcClient.sql("""
                SELECT id, capacity, active_order_count
                FROM riders
                WHERE id = :riderId
                FOR UPDATE SKIP LOCKED
                """)
                .param("riderId", riderId)
                .query((rs, rowNum) -> new LockedRider(
                        rs.getObject("id", UUID.class),
                        rs.getInt("capacity"),
                        rs.getInt("active_order_count")
                ))
                .optional();
    }

    public Optional<LockedRider> lockRiderForUpdate(UUID riderId) {
        return jdbcClient.sql("""
                SELECT id, capacity, active_order_count
                FROM riders
                WHERE id = :riderId
                FOR UPDATE
                """)
                .param("riderId", riderId)
                .query((rs, rowNum) -> new LockedRider(
                        rs.getObject("id", UUID.class),
                        rs.getInt("capacity"),
                        rs.getInt("active_order_count")
                ))
                .optional();
    }

    public boolean hasPendingOffer(UUID orderId) {
        Integer count = jdbcClient.sql("""
                SELECT COUNT(1)
                FROM dispatch_offers
                WHERE order_id = :orderId AND status = 'PENDING'
                """)
                .param("orderId", orderId)
                .query(Integer.class)
                .single();
        return count != null && count > 0;
    }

    public Set<UUID> findAlreadyOfferedRiderIds(UUID orderId) {
        List<UUID> ids = jdbcClient.sql("""
                SELECT rider_id
                FROM dispatch_offers
                WHERE order_id = :orderId
                """)
                .param("orderId", orderId)
                .query(UUID.class)
                .list();
        return new HashSet<>(ids);
    }

    public Set<UUID> findEligibleRiderIds(List<UUID> candidateIds) {
        if (candidateIds.isEmpty()) {
            return Set.of();
        }
        List<UUID> eligible = jdbcClient.sql("""
                SELECT r.id
                FROM riders r
                LEFT JOIN (
                    SELECT rider_id, COUNT(*) AS pending_count
                    FROM dispatch_offers
                    WHERE status = 'PENDING' AND expires_at > NOW()
                    GROUP BY rider_id
                ) p ON p.rider_id = r.id
                WHERE r.id IN (:candidateIds)
                  AND (r.active_order_count + COALESCE(p.pending_count, 0)) < r.capacity
                """)
                .param("candidateIds", candidateIds)
                .query(UUID.class)
                .list();
        return new HashSet<>(eligible);
    }

    public int countActivePendingOffersForRider(UUID riderId) {
        Integer count = jdbcClient.sql("""
                SELECT COUNT(*)
                FROM dispatch_offers
                WHERE rider_id = :riderId AND status = 'PENDING' AND expires_at > NOW()
                """)
                .param("riderId", riderId)
                .query(Integer.class)
                .single();
        return count != null ? count : 0;
    }

    public int countOffersForOrder(UUID orderId) {
        Integer count = jdbcClient.sql("""
                SELECT COUNT(*)
                FROM dispatch_offers
                WHERE order_id = :orderId
                """)
                .param("orderId", orderId)
                .query(Integer.class)
                .single();
        return count != null ? count : 0;
    }

    public Optional<UUID> insertOffer(
            UUID orderId,
            UUID riderId,
            int attemptNumber,
            double distanceMeters,
            Instant expiresAt
    ) {
        return jdbcClient.sql("""
                INSERT INTO dispatch_offers (order_id, rider_id, status, attempt_number, distance_meters, expires_at)
                VALUES (:orderId, :riderId, 'PENDING', :attemptNumber, :distanceMeters, :expiresAt)
                ON CONFLICT (order_id, rider_id) DO NOTHING
                RETURNING id
                """)
                .param("orderId", orderId)
                .param("riderId", riderId)
                .param("attemptNumber", attemptNumber)
                .param("distanceMeters", distanceMeters)
                .param("expiresAt", OffsetDateTime.ofInstant(expiresAt, ZoneOffset.UTC))
                .query(UUID.class)
                .optional();
    }

    public List<RiderOfferItem> findActiveOffersForRider(UUID riderId) {
        return jdbcClient.sql("""
                SELECT id, order_id, expires_at
                FROM dispatch_offers
                WHERE rider_id = :riderId
                  AND status = 'PENDING'
                  AND expires_at > NOW()
                ORDER BY offered_at ASC
                """)
                .param("riderId", riderId)
                .query((rs, rowNum) -> new RiderOfferItem(
                        rs.getObject("id", UUID.class),
                        rs.getObject("order_id", UUID.class),
                        rs.getObject("expires_at", OffsetDateTime.class).toInstant()
                ))
                .list();
    }

    public Optional<OfferRecord> findOfferById(UUID offerId) {
        return jdbcClient.sql("""
                SELECT id, order_id, rider_id, status, expires_at
                FROM dispatch_offers
                WHERE id = :offerId
                """)
                .param("offerId", offerId)
                .query((rs, rowNum) -> new OfferRecord(
                        rs.getObject("id", UUID.class),
                        rs.getObject("order_id", UUID.class),
                        rs.getObject("rider_id", UUID.class),
                        rs.getString("status"),
                        rs.getObject("expires_at", OffsetDateTime.class).toInstant()
                ))
                .optional();
    }

    public Optional<OfferRecord> lockOfferById(UUID offerId) {
        return jdbcClient.sql("""
                SELECT id, order_id, rider_id, status, expires_at
                FROM dispatch_offers
                WHERE id = :offerId
                FOR UPDATE
                """)
                .param("offerId", offerId)
                .query((rs, rowNum) -> new OfferRecord(
                        rs.getObject("id", UUID.class),
                        rs.getObject("order_id", UUID.class),
                        rs.getObject("rider_id", UUID.class),
                        rs.getString("status"),
                        rs.getObject("expires_at", OffsetDateTime.class).toInstant()
                ))
                .optional();
    }

    public int markOfferAccepted(UUID offerId, Instant now) {
        return jdbcClient.sql("""
                UPDATE dispatch_offers
                SET status = 'ACCEPTED',
                    responded_at = :now
                WHERE id = :offerId AND status = 'PENDING'
                """)
                .param("now", OffsetDateTime.ofInstant(now, ZoneOffset.UTC))
                .param("offerId", offerId)
                .update();
    }

    public int assignRiderToOrder(UUID orderId, UUID riderId, Instant now) {
        return jdbcClient.sql("""
                UPDATE orders
                SET rider_id = :riderId,
                    updated_at = :now,
                    version = version + 1
                WHERE id = :orderId
                  AND status = 'READY'
                  AND rider_id IS NULL
                """)
                .param("riderId", riderId)
                .param("now", OffsetDateTime.ofInstant(now, ZoneOffset.UTC))
                .param("orderId", orderId)
                .update();
    }

    public int incrementRiderActiveOrders(UUID riderId, Instant now) {
        return jdbcClient.sql("""
                UPDATE riders
                SET active_order_count = active_order_count + 1,
                    updated_at = :now
                WHERE id = :riderId
                  AND active_order_count < capacity
                """)
                .param("now", OffsetDateTime.ofInstant(now, ZoneOffset.UTC))
                .param("riderId", riderId)
                .update();
    }

    public List<UUID> expireDueOffers(int batchSize) {
        return jdbcClient.sql("""
                UPDATE dispatch_offers
                SET status = 'EXPIRED',
                    responded_at = NOW()
                WHERE id IN (
                    SELECT id
                    FROM dispatch_offers
                    WHERE status = 'PENDING' AND expires_at <= NOW()
                    ORDER BY expires_at ASC
                    LIMIT :batchSize
                    FOR UPDATE SKIP LOCKED
                )
                RETURNING order_id
                """)
                .param("batchSize", batchSize)
                .query(UUID.class)
                .list();
    }

    public void supersedePendingOffersForOrder(UUID orderId) {
        jdbcClient.sql("""
                UPDATE dispatch_offers
                SET status = 'SUPERSEDED',
                    responded_at = NOW()
                WHERE order_id = :orderId AND status = 'PENDING'
                """)
                .param("orderId", orderId)
                .update();
    }

    public List<UUID> findUnassignedReadyOrdersWithoutPendingOffer(int limit) {
        return jdbcClient.sql("""
                SELECT o.id
                FROM orders o
                WHERE o.status = 'READY'
                  AND o.rider_id IS NULL
                  AND NOT EXISTS (
                      SELECT 1
                      FROM dispatch_offers d
                      WHERE d.order_id = o.id AND d.status = 'PENDING'
                  )
                ORDER BY o.ready_at ASC NULLS LAST
                LIMIT :limit
                """)
                .param("limit", limit)
                .query(UUID.class)
                .list();
    }

    public List<ActiveOrderLeg> findActiveOrderLegsForRiders(List<UUID> riderIds) {
        if (riderIds == null || riderIds.isEmpty()) {
            return List.of();
        }
        return jdbcClient.sql("""
                SELECT o.rider_id, o.id AS order_id, o.restaurant_id,
                       r.lat AS restaurant_lat, r.lng AS restaurant_lng,
                       o.delivery_lat, o.delivery_lng
                FROM orders o
                JOIN restaurants r ON r.id = o.restaurant_id
                WHERE o.rider_id IN (:riderIds)
                  AND o.status IN ('READY', 'PICKED_UP')
                """)
                .param("riderIds", riderIds)
                .query((rs, rowNum) -> new ActiveOrderLeg(
                        rs.getObject("rider_id", UUID.class),
                        rs.getObject("order_id", UUID.class),
                        rs.getObject("restaurant_id", UUID.class),
                        rs.getDouble("restaurant_lat"),
                        rs.getDouble("restaurant_lng"),
                        rs.getDouble("delivery_lat"),
                        rs.getDouble("delivery_lng")
                ))
                .list();
    }

    public int countUnassignedReadyOrders() {
        Integer count = jdbcClient.sql("""
                SELECT COUNT(*)
                FROM orders
                WHERE status = 'READY' AND rider_id IS NULL
                """)
                .query(Integer.class)
                .single();
        return count != null ? count : 0;
    }

    public int countOnlineRidersWithCapacity() {
        Integer count = jdbcClient.sql("""
                SELECT COUNT(*)
                FROM riders
                WHERE status = 'ONLINE' AND active_order_count < capacity
                """)
                .query(Integer.class)
                .single();
        return count != null ? count : 0;
    }

    public int countBatchedRiders() {
        Integer count = jdbcClient.sql("""
                SELECT COUNT(*)
                FROM riders
                WHERE active_order_count >= 2
                """)
                .query(Integer.class)
                .single();
        return count != null ? count : 0;
    }
}
