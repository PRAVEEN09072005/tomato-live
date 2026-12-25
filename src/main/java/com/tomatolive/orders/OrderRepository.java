package com.tomatolive.orders;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.tomatolive.auth.UserRole;
import com.tomatolive.common.ApiException;
import com.tomatolive.common.DbTime;
import com.tomatolive.common.ErrorCode;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

import java.math.BigDecimal;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * SQL access for orders and their audit trail.
 * State-changing callers hold a {@code FOR UPDATE} row lock acquired via
 * {@link #findByIdForUpdate(UUID)}; conditional UPDATEs add a second guard.
 */
@Repository
public class OrderRepository {

    private static final String COLUMNS = """
            id, customer_id, restaurant_id, rider_id, status, payment_status, payment_reference,
            subtotal, delivery_fee, total, currency, items::text AS items_json, delivery_address,
            delivery_lat, delivery_lng, notes, idempotency_key, accepted_at, ready_at, picked_up_at,
            delivered_at, cancelled_at, created_at, updated_at
            """;

    private static final RowMapper<OrderRow> ORDER_MAPPER = (rs, rowNum) -> new OrderRow(
            rs.getObject("id", UUID.class),
            rs.getObject("customer_id", UUID.class),
            rs.getObject("restaurant_id", UUID.class),
            rs.getObject("rider_id", UUID.class),
            OrderStatus.valueOf(rs.getString("status")),
            rs.getString("payment_status"),
            rs.getString("payment_reference"),
            rs.getBigDecimal("subtotal"),
            rs.getBigDecimal("delivery_fee"),
            rs.getBigDecimal("total"),
            rs.getString("currency"),
            rs.getString("items_json"),
            rs.getString("delivery_address"),
            rs.getDouble("delivery_lat"),
            rs.getDouble("delivery_lng"),
            rs.getString("notes"),
            rs.getString("idempotency_key"),
            instant(rs, "accepted_at"),
            instant(rs, "ready_at"),
            instant(rs, "picked_up_at"),
            instant(rs, "delivered_at"),
            instant(rs, "cancelled_at"),
            instant(rs, "created_at"),
            instant(rs, "updated_at")
    );

    private final JdbcTemplate jdbc;
    private final ObjectMapper objectMapper;

    public OrderRepository(JdbcTemplate jdbc, ObjectMapper objectMapper) {
        this.jdbc = jdbc;
        this.objectMapper = objectMapper;
    }

    /**
     * Idempotent insert: the unique index on (customer_id, idempotency_key) makes concurrent
     * duplicates a no-op. Returns 1 for the creator and 0 for an idempotent replay.
     */
    public int insertIdempotent(UUID id, UUID customerId, UUID restaurantId, BigDecimal subtotal, BigDecimal deliveryFee,
                                BigDecimal total, String currency, String itemsJson, String deliveryAddress,
                                double deliveryLat, double deliveryLng, String notes, String idempotencyKey) {
        return jdbc.update("""
                        INSERT INTO orders (
                            id, customer_id, restaurant_id, subtotal, delivery_fee, total, currency,
                            items, delivery_address, delivery_lat, delivery_lng, notes, idempotency_key
                        ) VALUES (?, ?, ?, ?, ?, ?, ?, CAST(? AS jsonb), ?, ?, ?, ?, ?)
                        ON CONFLICT (customer_id, idempotency_key) DO NOTHING
                        """,
                id, customerId, restaurantId, subtotal, deliveryFee, total, currency,
                itemsJson, deliveryAddress, deliveryLat, deliveryLng, notes, idempotencyKey);
    }

    public Optional<OrderRow> findById(UUID id) {
        return jdbc.query("SELECT " + COLUMNS + " FROM orders WHERE id = ?", ORDER_MAPPER, id)
                .stream().findFirst();
    }

    /** Pessimistic row lock used by every state transition and payment application. */
    public Optional<OrderRow> findByIdForUpdate(UUID id) {
        return jdbc.query("SELECT " + COLUMNS + " FROM orders WHERE id = ? FOR UPDATE", ORDER_MAPPER, id)
                .stream().findFirst();
    }

    public Optional<OrderRow> findByIdempotencyKey(UUID customerId, String idempotencyKey) {
        return jdbc.query("SELECT " + COLUMNS + " FROM orders WHERE customer_id = ? AND idempotency_key = ?",
                        ORDER_MAPPER, customerId, idempotencyKey)
                .stream().findFirst();
    }

    /**
     * Applies a state machine transition with a lock-protected conditional UPDATE.
     * Expected failures (not found / concurrent state change) surface as 409 envelopes.
     */
    public OrderRow applyTransition(OrderRow current, OrderStatus target, Instant at) {
        String sql = switch (target) {
            case ACCEPTED -> "UPDATE orders SET status = 'ACCEPTED', accepted_at = ?, updated_at = ? "
                    + "WHERE id = ? AND status = CAST(? AS order_status) AND rider_id IS NULL";
            case READY -> "UPDATE orders SET status = 'READY', ready_at = ?, updated_at = ? "
                    + "WHERE id = ? AND status = CAST(? AS order_status) AND rider_id IS NULL";
            case PICKED_UP -> "UPDATE orders SET status = 'PICKED_UP', picked_up_at = ?, updated_at = ? "
                    + "WHERE id = ? AND status = CAST(? AS order_status)";
            case DELIVERED -> "UPDATE orders SET status = 'DELIVERED', delivered_at = ?, updated_at = ? "
                    + "WHERE id = ? AND status = CAST(? AS order_status)";
            case CANCELLED -> "UPDATE orders SET status = 'CANCELLED', cancelled_at = ?, updated_at = ? "
                    + "WHERE id = ? AND status = CAST(? AS order_status)";
            default -> throw ApiException.conflict(ErrorCode.ILLEGAL_TRANSITION,
                    "Unsupported transition target: " + target, null);
        };
        int updated = jdbc.update(sql, DbTime.ts(at), DbTime.ts(at), current.id(), current.status().name());
        if (updated != 1) {
            throw ApiException.conflict(ErrorCode.ILLEGAL_TRANSITION,
                    "Order state changed concurrently; refresh and retry", null);
        }
        return findById(current.id()).orElseThrow(() -> ApiException.notFound("Order not found"));
    }

    /** Cancels any outstanding offer when the order is safely cancelled. */
    public int cancelPendingOffers(UUID orderId) {
        return jdbc.update("""
                UPDATE dispatch_offers
                   SET status = 'CANCELLED', responded_at = now()
                 WHERE order_id = ? AND status = 'PENDING'
                """, orderId);
    }

    /** Atomically frees one unit of rider capacity; never drops below zero. */
    public int releaseRiderCapacity(UUID riderId) {
        if (riderId == null) {
            return 0;
        }
        return jdbc.update("""
                UPDATE riders
                   SET active_orders = GREATEST(active_orders - 1, 0), updated_at = now()
                 WHERE user_id = ?
                """, riderId);
    }

    /** Records a verified successful payment. Idempotency is guaranteed by payment_events. */
    public int markPaymentSucceeded(UUID orderId, String paymentReference, Instant at) {
        return jdbc.update("""
                UPDATE orders
                   SET payment_status = 'SUCCEEDED',
                       payment_reference = COALESCE(?, payment_reference),
                       updated_at = ?
                 WHERE id = ?
                """, paymentReference, DbTime.ts(at), orderId);
    }

    public void insertEvent(UUID orderId, String eventType, OrderStatus fromStatus, OrderStatus toStatus,
                            UUID actorId, UserRole actorRole, Object details) {
        jdbc.update("""
                        INSERT INTO order_events (order_id, event_type, from_status, to_status, actor_id, actor_role, details)
                        VALUES (?, ?, CAST(? AS order_status), CAST(? AS order_status), ?, CAST(? AS user_role), CAST(? AS jsonb))
                        """,
                orderId, eventType,
                fromStatus == null ? null : fromStatus.name(),
                toStatus == null ? null : toStatus.name(),
                actorId,
                actorRole == null ? null : actorRole.name(),
                toJson(details == null ? java.util.Map.of() : details));
    }

    public OrderResponse toResponse(OrderRow row) {
        return new OrderResponse(
                row.id(), row.customerId(), row.restaurantId(), row.riderId(), row.status(),
                row.paymentStatus(), row.paymentReference(), row.subtotal(), row.deliveryFee(), row.total(),
                row.currency(), parseItems(row.itemsJson()), row.deliveryAddress(), row.deliveryLat(),
                row.deliveryLng(), row.notes(), row.acceptedAt(), row.readyAt(), row.pickedUpAt(),
                row.deliveredAt(), row.cancelledAt(), row.createdAt(), row.updatedAt());
    }

    public List<OrderItem> parseItems(String itemsJson) {
        if (itemsJson == null || itemsJson.isBlank()) {
            return List.of();
        }
        try {
            return objectMapper.readValue(itemsJson, new TypeReference<List<OrderItem>>() { });
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException("Stored order items are not valid JSON", ex);
        }
    }

    public String toJson(Object value) {
        try {
            return objectMapper.writeValueAsString(value);
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException("Could not serialize event details", ex);
        }
    }

    private static Instant instant(ResultSet rs, String column) throws SQLException {
        OffsetDateTime value = rs.getObject(column, OffsetDateTime.class);
        return value == null ? null : value.toInstant();
    }
}
