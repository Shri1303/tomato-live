package com.tomato.live.support;

import com.tomato.live.order.OrderStatus;
import com.tomato.live.order.PaymentStatus;
import com.tomato.live.support.SupportDtos.DelayClassification;
import com.tomato.live.support.SupportDtos.OpsDelayRecord;
import com.tomato.live.support.SupportDtos.OrderDiagnosticSnapshot;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Repository
public class SupportRepository {

    private final JdbcClient jdbcClient;

    public SupportRepository(JdbcClient jdbcClient) {
        this.jdbcClient = jdbcClient;
    }

    public Optional<UUID> findLatestOrderIdForCustomer(UUID customerId) {
        return jdbcClient.sql("""
                SELECT id
                FROM orders
                WHERE customer_id = :customerId
                ORDER BY placed_at DESC
                LIMIT 1
                """)
                .param("customerId", customerId)
                .query(UUID.class)
                .optional();
    }

    public Optional<OrderDiagnosticSnapshot> findOrderDiagnosticSnapshot(UUID orderId) {
        return jdbcClient.sql("""
                SELECT o.id, o.customer_id, o.restaurant_id, r.name AS restaurant_name,
                       o.rider_id, o.status, o.payment_status, o.total,
                       o.placed_at, o.paid_at, o.accepted_at, o.ready_at,
                       o.picked_up_at, o.delivered_at, o.cancelled_at, o.cancel_reason,
                       COALESCE(d.total_offers, 0) AS total_offers,
                       COALESCE(d.expired_offers, 0) AS expired_offers,
                       COALESCE(d.pending_offers, 0) AS pending_offers,
                       d.accepted_offer_at
                FROM orders o
                JOIN restaurants r ON r.id = o.restaurant_id
                LEFT JOIN (
                    SELECT order_id,
                           COUNT(*) AS total_offers,
                           COUNT(*) FILTER (WHERE status = 'EXPIRED') AS expired_offers,
                           COUNT(*) FILTER (WHERE status = 'PENDING') AS pending_offers,
                           MAX(responded_at) FILTER (WHERE status = 'ACCEPTED') AS accepted_offer_at
                    FROM dispatch_offers
                    WHERE order_id = :orderId
                    GROUP BY order_id
                ) d ON d.order_id = o.id
                WHERE o.id = :orderId
                """)
                .param("orderId", orderId)
                .query(SupportRepository::mapSnapshot)
                .optional();
    }

    public void logDelayClassification(
            UUID orderId,
            UUID actorId,
            String question,
            OrderStatus orderStatus,
            DelayClassification classification
    ) {
        jdbcClient.sql("""
                INSERT INTO support_delay_classifications (
                    order_id, actor_id, question, order_status,
                    delay_reason, is_delayed, delay_minutes, ops_summary
                )
                VALUES (
                    :orderId, :actorId, :question, :orderStatus,
                    :delayReason, :isDelayed, :delayMinutes, :opsSummary
                )
                """)
                .param("orderId", orderId)
                .param("actorId", actorId)
                .param("question", question)
                .param("orderStatus", orderStatus.name())
                .param("delayReason", classification.reason().name())
                .param("isDelayed", classification.isDelayed())
                .param("delayMinutes", classification.delayMinutes())
                .param("opsSummary", classification.opsSummary())
                .update();
    }

    public List<OpsDelayRecord> findRecentDelayRecords(DelayReason reasonFilter, int limit) {
        int safeLimit = Math.max(1, Math.min(limit, 200));
        if (reasonFilter != null) {
            return jdbcClient.sql("""
                    SELECT id, order_id, order_status, delay_reason,
                           is_delayed, delay_minutes, ops_summary, created_at
                    FROM support_delay_classifications
                    WHERE delay_reason = :reason
                    ORDER BY created_at DESC
                    LIMIT :limit
                    """)
                    .param("reason", reasonFilter.name())
                    .param("limit", safeLimit)
                    .query(SupportRepository::mapOpsRecord)
                    .list();
        }

        return jdbcClient.sql("""
                SELECT id, order_id, order_status, delay_reason,
                       is_delayed, delay_minutes, ops_summary, created_at
                FROM support_delay_classifications
                ORDER BY created_at DESC
                LIMIT :limit
                """)
                .param("limit", safeLimit)
                .query(SupportRepository::mapOpsRecord)
                .list();
    }

    private static OrderDiagnosticSnapshot mapSnapshot(ResultSet rs, int rowNum) throws SQLException {
        return new OrderDiagnosticSnapshot(
                rs.getObject("id", UUID.class),
                rs.getObject("customer_id", UUID.class),
                rs.getObject("restaurant_id", UUID.class),
                rs.getString("restaurant_name"),
                rs.getObject("rider_id", UUID.class),
                OrderStatus.valueOf(rs.getString("status")),
                PaymentStatus.valueOf(rs.getString("payment_status")),
                rs.getBigDecimal("total"),
                toInstant(rs, "placed_at"),
                toInstant(rs, "paid_at"),
                toInstant(rs, "accepted_at"),
                toInstant(rs, "ready_at"),
                toInstant(rs, "picked_up_at"),
                toInstant(rs, "delivered_at"),
                toInstant(rs, "cancelled_at"),
                rs.getString("cancel_reason"),
                rs.getInt("total_offers"),
                rs.getInt("expired_offers"),
                rs.getInt("pending_offers"),
                toInstant(rs, "accepted_offer_at")
        );
    }

    private static OpsDelayRecord mapOpsRecord(ResultSet rs, int rowNum) throws SQLException {
        return new OpsDelayRecord(
                rs.getLong("id"),
                rs.getObject("order_id", UUID.class),
                OrderStatus.valueOf(rs.getString("order_status")),
                DelayReason.valueOf(rs.getString("delay_reason")),
                rs.getBoolean("is_delayed"),
                rs.getInt("delay_minutes"),
                rs.getString("ops_summary"),
                toInstant(rs, "created_at")
        );
    }

    private static Instant toInstant(ResultSet rs, String column) throws SQLException {
        OffsetDateTime odt = rs.getObject(column, OffsetDateTime.class);
        return odt != null ? odt.toInstant() : null;
    }
}
