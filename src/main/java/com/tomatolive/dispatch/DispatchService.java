package com.tomatolive.dispatch;

import com.tomatolive.common.DbTime;
import com.tomatolive.common.Haversine;
import com.tomatolive.config.TomatoProperties;
import com.tomatolive.orders.OrderRepository;
import com.tomatolive.orders.OrderRow;
import com.tomatolive.orders.OrderStatus;
import com.tomatolive.rider.RiderLocationService;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * M4 — finds the nearest eligible online rider and creates a 30-second offer.
 *
 * <p>Runs only from the async worker, never inside an HTTP request thread. The order row is
 * locked first, then its pending offer (same lock order as {@link OfferService} and order
 * cancellation), which serialises concurrent attempts for one order. The partial unique index
 * {@code uq_dispatch_offers_one_pending_per_order} is the final database-level guarantee.</p>
 */
@Service
public class DispatchService {

    private static final String PENDING_OFFER_FOR_UPDATE = """
            SELECT id, order_id, rider_id, status, expires_at, responded_at, created_at
              FROM dispatch_offers
             WHERE order_id = ? AND status = 'PENDING'
             FOR UPDATE
            """;

    static final org.springframework.jdbc.core.RowMapper<OfferRow> OFFER_MAPPER = (rs, rowNum) -> new OfferRow(
            rs.getObject("id", UUID.class),
            rs.getObject("order_id", UUID.class),
            rs.getObject("rider_id", UUID.class),
            rs.getString("status"),
            toInstant(rs.getObject("expires_at", OffsetDateTime.class)),
            toInstant(rs.getObject("responded_at", OffsetDateTime.class)),
            toInstant(rs.getObject("created_at", OffsetDateTime.class))
    );

    private final JdbcTemplate jdbc;
    private final OrderRepository orders;
    private final RiderLocationService riderLocationService;
    private final TomatoProperties properties;

    public DispatchService(JdbcTemplate jdbc, OrderRepository orders,
                           RiderLocationService riderLocationService, TomatoProperties properties) {
        this.jdbc = jdbc;
        this.orders = orders;
        this.riderLocationService = riderLocationService;
        this.properties = properties;
    }

    /**
     * Attempts to create the next offer for a READY, unassigned order.
     * Idempotent: an active pending offer or an already assigned/cancelled order is skipped.
     */
    @Transactional
    public DispatchResult dispatchOrder(UUID orderId) {
        Optional<OrderRow> lockedOrder = orders.findByIdForUpdate(orderId);
        if (lockedOrder.isEmpty()) {
            return new DispatchResult("ORDER_NOT_FOUND", orderId, null, null);
        }
        OrderRow order = lockedOrder.get();
        if (order.status() != OrderStatus.READY || order.riderId() != null) {
            return new DispatchResult("NOT_DISPATCHABLE", orderId, null, null);
        }

        Instant now = dbNow();

        // Lock any pending offer after the order (consistent lock order: order -> offer).
        List<OfferRow> pendingOffers = jdbc.query(PENDING_OFFER_FOR_UPDATE, OFFER_MAPPER, orderId);
        if (!pendingOffers.isEmpty()) {
            OfferRow pending = pendingOffers.getFirst();
            if (pending.expiresAt().isAfter(now)) {
                return new DispatchResult("OFFER_PENDING", orderId, pending.id(), pending.riderId());
            }
            // The expiry sweeper has not run yet; expire it now and continue to the next rider.
            int expired = jdbc.update("""
                    UPDATE dispatch_offers SET status = 'EXPIRED', responded_at = ?
                     WHERE id = ? AND status = 'PENDING'
                    """, DbTime.ts(now), pending.id());
            if (expired == 1) {
                Map<String, Object> details = new LinkedHashMap<>();
                details.put("offer_id", pending.id().toString());
                details.put("rider_id", pending.riderId().toString());
                details.put("reason", "expired_during_dispatch");
                orders.insertEvent(orderId, "OFFER_EXPIRED", null, null, null, null, details);
            }
        }

        List<PickupPoint> points = jdbc.query(
                "SELECT lat, lng FROM restaurant_profiles WHERE user_id = ?",
                (rs, rowNum) -> new PickupPoint(rs.getDouble("lat"), rs.getDouble("lng")),
                order.restaurantId());
        if (points.isEmpty()) {
            return new DispatchResult("RESTAURANT_NOT_FOUND", orderId, null, null);
        }
        PickupPoint pickup = points.getFirst();

        // Redis GEOSEARCH within the configured radius, nearest first; expired presence TTLs are excluded.
        List<RiderLocationService.RiderCandidate> candidates = riderLocationService.findNearestOnlineRiders(
                pickup.lat(), pickup.lng(), properties.getDispatch().getRadiusKm(),
                properties.getDispatch().getCandidateLimit());
        if (candidates.isEmpty()) {
            return new DispatchResult("NO_ELIGIBLE_RIDER", orderId, null, null);
        }

        // Never offer the same order to the same rider twice; re-offers go to the next rider.
        Set<UUID> alreadyOffered = new HashSet<>(jdbc.queryForList(
                "SELECT rider_id FROM dispatch_offers WHERE order_id = ?", UUID.class, orderId));

        double offerTimeoutSeconds = properties.getDispatch().getOfferTimeoutSeconds();
        for (RiderLocationService.RiderCandidate candidate : candidates) {
            if (alreadyOffered.contains(candidate.riderId())) {
                continue;
            }
            Optional<Workload> workload = jdbc.query("""
                            SELECT capacity, active_orders, is_active FROM riders WHERE user_id = ?
                            """,
                    (rs, rowNum) -> new Workload(rs.getInt("capacity"), rs.getInt("active_orders"),
                            rs.getBoolean("is_active")),
                    candidate.riderId()).stream().findFirst();
            if (workload.isEmpty()) {
                continue;
            }
            Workload rider = workload.get();
            if (!rider.active() || rider.activeOrders() >= rider.capacity()) {
                // At capacity right now: skip to the next nearest online rider.
                continue;
            }

            UUID offerId = UUID.randomUUID();
            // ON CONFLICT DO NOTHING covers both unique constraints:
            //   (order_id, rider_id) and the partial unique "one PENDING offer per order".
            int inserted = jdbc.update("""
                            INSERT INTO dispatch_offers (id, order_id, rider_id, status, expires_at, created_at)
                            VALUES (?, ?, ?, 'PENDING',
                                    now() + make_interval(secs => CAST(? AS double precision)), now())
                            ON CONFLICT DO NOTHING
                            """,
                    offerId, orderId, candidate.riderId(), offerTimeoutSeconds);
            if (inserted == 1) {
                Map<String, Object> details = new LinkedHashMap<>();
                details.put("offer_id", offerId.toString());
                details.put("rider_id", candidate.riderId().toString());
                details.put("distance_km", Haversine.round2(candidate.distanceKm()));
                details.put("offer_timeout_seconds", offerTimeoutSeconds);
                orders.insertEvent(orderId, "OFFER_CREATED", null, null, null, null, details);
                return new DispatchResult("OFFERED", orderId, offerId, candidate.riderId());
            }
        }

        return new DispatchResult("NO_ELIGIBLE_RIDER", orderId, null, null);
    }

    private Instant dbNow() {
        OffsetDateTime now = jdbc.queryForObject("SELECT now()", OffsetDateTime.class);
        return now == null ? Instant.now() : now.toInstant();
    }

    static Instant toInstant(OffsetDateTime value) {
        return value == null ? null : value.toInstant();
    }

    private record PickupPoint(double lat, double lng) {
    }

    private record Workload(int capacity, int activeOrders, boolean active) {
    }
}
