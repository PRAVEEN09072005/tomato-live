package com.tomatolive.support;

import com.tomatolive.common.ApiException;
import com.tomatolive.orders.OrderRepository;
import com.tomatolive.orders.OrderRow;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

/**
 * Tool 1 for M7 support: reads the order, its restaurant and its dispatch-offer history.
 * Every value returned here originates from PostgreSQL; no free-form model can alter it.
 */
@Component
public class OrderLookupTool {

    private final JdbcTemplate jdbc;
    private final OrderRepository orders;

    public OrderLookupTool(JdbcTemplate jdbc, OrderRepository orders) {
        this.jdbc = jdbc;
        this.orders = orders;
    }

    public OrderSnapshot lookup(UUID orderId) {
        OrderRow order = orders.findById(orderId).orElseThrow(() -> ApiException.notFound("Order not found"));

        OffsetDateTime dbNow = jdbc.queryForObject("SELECT now()", OffsetDateTime.class);
        Instant now = dbNow == null ? Instant.now() : dbNow.toInstant();

        List<RestaurantInfo> restaurants = jdbc.query("""
                        SELECT name, lat, lng, prep_time_seconds
                          FROM restaurant_profiles WHERE user_id = ?
                        """,
                (rs, rowNum) -> new RestaurantInfo(
                        rs.getString("name"), rs.getDouble("lat"), rs.getDouble("lng"),
                        rs.getInt("prep_time_seconds")),
                order.restaurantId());
        RestaurantInfo restaurant = restaurants.stream().findFirst()
                .orElse(new RestaurantInfo("Unknown restaurant", 0.0, 0.0, 0));

        OfferStats stats = jdbc.queryForObject("""
                        SELECT COUNT(*)::int AS total,
                               COUNT(*) FILTER (WHERE status = 'PENDING')::int AS pending,
                               COUNT(*) FILTER (WHERE status = 'EXPIRED')::int AS expired,
                               COUNT(*) FILTER (WHERE status = 'REJECTED')::int AS rejected,
                               COUNT(*) FILTER (WHERE status = 'ACCEPTED')::int AS accepted,
                               COUNT(*) FILTER (WHERE status = 'CANCELLED')::int AS cancelled,
                               MAX(created_at) AS last_offered_at
                          FROM dispatch_offers WHERE order_id = ?
                        """,
                (rs, rowNum) -> new OfferStats(
                        rs.getInt("total"), rs.getInt("pending"), rs.getInt("expired"),
                        rs.getInt("rejected"), rs.getInt("accepted"), rs.getInt("cancelled"),
                        toInstant(rs.getObject("last_offered_at", OffsetDateTime.class)),
                        null, null),
                orderId);

        List<LatestOffer> latestRows = jdbc.query("""
                        SELECT status, expires_at FROM dispatch_offers
                         WHERE order_id = ?
                         ORDER BY created_at DESC, id DESC LIMIT 1
                        """,
                (rs, rowNum) -> new LatestOffer(rs.getString("status"),
                        toInstant(rs.getObject("expires_at", OffsetDateTime.class))),
                orderId);
        LatestOffer latest = latestRows.stream().findFirst().orElse(null);

        OfferStats complete = new OfferStats(
                stats.total(), stats.pending(), stats.expired(), stats.rejected(), stats.accepted(),
                stats.cancelled(), stats.lastOfferedAt(),
                latest == null ? null : latest.status(),
                latest == null ? null : latest.expiresAt());
        return new OrderSnapshot(order, restaurant, complete, now);
    }

    private static Instant toInstant(OffsetDateTime value) {
        return value == null ? null : value.toInstant();
    }

    public record OrderSnapshot(OrderRow order, RestaurantInfo restaurant, OfferStats offers, Instant now) {
    }

    public record RestaurantInfo(String name, double lat, double lng, int prepTimeSeconds) {
    }

    public record OfferStats(
            int total,
            int pending,
            int expired,
            int rejected,
            int accepted,
            int cancelled,
            Instant lastOfferedAt,
            String latestStatus,
            Instant latestExpiresAt
    ) {
    }

    private record LatestOffer(String status, Instant expiresAt) {
    }
}
