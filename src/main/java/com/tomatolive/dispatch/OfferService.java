package com.tomatolive.dispatch;

import com.tomatolive.common.AfterCommit;
import com.tomatolive.common.ApiException;
import com.tomatolive.common.CurrentUser;
import com.tomatolive.common.DbTime;
import com.tomatolive.common.ErrorCode;
import com.tomatolive.config.TomatoProperties;
import com.tomatolive.orders.OrderRepository;
import com.tomatolive.orders.OrderRow;
import com.tomatolive.orders.OrderStatus;
import com.tomatolive.rider.AcceptResponse;
import com.tomatolive.rider.OfferSummary;
import com.tomatolive.rider.OffersResponse;
import com.tomatolive.rider.RejectResponse;
import com.tomatolive.rider.RiderLocationService;
import com.tomatolive.tracking.TrackingService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * M4 — transactional offer acceptance / rejection and the rider inbox.
 *
 * <p><strong>Why TransactionTemplate instead of @Transactional?</strong> A late accept (or a
 * capacity failure) must both mutate the offer (EXPIRED/REJECTED) and return HTTP 409. Throwing
 * inside a proxied transaction would roll that mutation back. Here the transaction commits the
 * outcome first; the controller-facing method throws the stored {@link ApiException} only after
 * {@code execute(...)} has committed.</p>
 *
 * <p><strong>Lock protocol (deadlock-free order):</strong>
 * read offer.order_id → lock {@code orders} row {@code FOR UPDATE} → lock {@code dispatch_offers}
 * row {@code FOR UPDATE} → lock {@code riders} row {@code FOR UPDATE}. Cancellation, dispatch and
 * payment all use the same order-then-offer direction.</p>
 *
 * <p><strong>Zero double assignment:</strong> after locking, conditional updates require
 * {@code orders.rider_id IS NULL AND status='READY'} and {@code offer.status='PENDING' AND
 * expires_at > now}. Any guard mismatch marks the transaction rollback-only.</p>
 *
 * <p><strong>Zero capacity overflow:</strong> the rider row is locked, capacity is checked, and
 * the increment runs as {@code UPDATE ... WHERE active_orders < capacity}. A CHECK constraint
 * ({@code active_orders <= capacity}) backs this up at the schema level.</p>
 */
@Service
public class OfferService {

    private static final Logger log = LoggerFactory.getLogger(OfferService.class);

    private static final String OFFER_COLUMNS = """
            id, order_id, rider_id, status, expires_at, responded_at, created_at
            """;

    private final JdbcTemplate jdbc;
    private final OrderRepository orders;
    private final DispatchQueue queue;
    private final TrackingService trackingService;
    private final TomatoProperties properties;
    private final TransactionTemplate tx;

    public OfferService(JdbcTemplate jdbc, OrderRepository orders, DispatchQueue queue,
                        TrackingService trackingService, TomatoProperties properties,
                        PlatformTransactionManager transactionManager) {
        this.jdbc = jdbc;
        this.orders = orders;
        this.queue = queue;
        this.trackingService = trackingService;
        this.properties = properties;
        this.tx = new TransactionTemplate(transactionManager);
    }

    // ---------------------------------------------------------------------
    // Rider inbox
    // ---------------------------------------------------------------------

    /** Returns only PENDING, unexpired offers for READY orders that are still unassigned. */
    public OffersResponse listOffers(UUID riderId, CurrentUser actor) {
        RiderLocationService.authorizeRider(riderId, actor);
        List<OfferSummary> offers = jdbc.query("""
                        SELECT f.id, f.order_id, f.rider_id, f.status, f.expires_at, f.created_at,
                               GREATEST(0, FLOOR(EXTRACT(EPOCH FROM (f.expires_at - now()))))::bigint AS expires_in_seconds,
                               rp.name AS restaurant_name, rp.lat AS restaurant_lat, rp.lng AS restaurant_lng,
                               o.total, o.currency, o.delivery_address, o.delivery_lat, o.delivery_lng
                          FROM dispatch_offers f
                          JOIN orders o ON o.id = f.order_id
                          JOIN restaurant_profiles rp ON rp.user_id = o.restaurant_id
                         WHERE f.rider_id = ?
                           AND f.status = 'PENDING'
                           AND f.expires_at > now()
                           AND o.status = 'READY'
                           AND o.rider_id IS NULL
                         ORDER BY f.created_at ASC
                        """,
                (rs, rowNum) -> {
                    double restLat = rs.getDouble("restaurant_lat");
                    double restLng = rs.getDouble("restaurant_lng");
                    double delLat = rs.getDouble("delivery_lat");
                    double delLng = rs.getDouble("delivery_lng");
                    return new OfferSummary(
                            rs.getObject("id", UUID.class),
                            rs.getObject("order_id", UUID.class),
                            rs.getObject("rider_id", UUID.class),
                            rs.getString("status"),
                            toInstant(rs.getObject("expires_at", OffsetDateTime.class)),
                            rs.getLong("expires_in_seconds"),
                            toInstant(rs.getObject("created_at", OffsetDateTime.class)),
                            rs.getString("restaurant_name"),
                            rs.getBigDecimal("total"),
                            rs.getString("currency"),
                            rs.getString("delivery_address"),
                            delLat, delLng, restLat, restLng);
                }, riderId);
        return new OffersResponse(offers);
    }

    // ---------------------------------------------------------------------
    // Accept
    // ---------------------------------------------------------------------

    /**
     * Accepts an offer as the given rider.
     *
     * @throws ApiException 409 OFFER_EXPIRED (late), OFFER_ALREADY_HANDLED, RIDER_CAPACITY_FULL,
     *                      ORDER_NOT_AVAILABLE; 404 OFFER_NOT_FOUND
     */
    public AcceptResponse accept(UUID riderId, UUID offerId, CurrentUser actor) {
        RiderLocationService.authorizeRider(riderId, actor);
        AcceptOutcome outcome = tx.execute(status -> acceptInTransaction(riderId, offerId, actor, status));
        if (outcome == null) {
            throw new IllegalStateException("Offer acceptance transaction returned no outcome");
        }
        if (outcome.error() != null) {
            throw outcome.error();
        }
        return outcome.response();
    }

    private AcceptOutcome acceptInTransaction(UUID riderId, UUID offerId, CurrentUser actor, TransactionStatus txStatus) {
        // Step 1: resolve the order id without locking, then always lock the order first.
        List<UUID> orderRefs = jdbc.queryForList(
                "SELECT order_id FROM dispatch_offers WHERE id = ?", UUID.class, offerId);
        if (orderRefs.isEmpty()) {
            return AcceptOutcome.failure(notFoundOffer(offerId));
        }
        UUID orderId = orderRefs.getFirst();
        Optional<OrderRow> lockedOrder = orders.findByIdForUpdate(orderId);
        if (lockedOrder.isEmpty()) {
            return AcceptOutcome.failure(notFoundOffer(offerId));
        }
        OrderRow order = lockedOrder.get();

        // Step 2: lock the offer row after the order (consistent global lock order).
        List<OfferRow> offerRows = jdbc.query(
                "SELECT " + OFFER_COLUMNS + " FROM dispatch_offers WHERE id = ? FOR UPDATE",
                DispatchService.OFFER_MAPPER, offerId);
        if (offerRows.isEmpty()) {
            return AcceptOutcome.failure(notFoundOffer(offerId));
        }
        OfferRow offer = offerRows.getFirst();
        if (!offer.riderId().equals(riderId)) {
            // Do not reveal offers addressed to another rider.
            return AcceptOutcome.failure(notFoundOffer(offerId));
        }

        Instant now = dbNow();

        // Step 3: validate state under lock. Failures mutate the offer and commit before returning.
        if (!"PENDING".equals(offer.status())) {
            String code = "EXPIRED".equals(offer.status()) ? ErrorCode.OFFER_EXPIRED : ErrorCode.OFFER_ALREADY_HANDLED;
            Map<String, Object> details = offerDetails(offer);
            details.put("offer_status", offer.status());
            return AcceptOutcome.failure(ApiException.conflict(code,
                    "EXPIRED".equals(offer.status())
                            ? "Offer has already expired" : "Offer has already been handled",
                    details));
        }

        if (!offer.expiresAt().isAfter(now)) {
            int updated = jdbc.update("""
                    UPDATE dispatch_offers SET status = 'EXPIRED', responded_at = ?
                     WHERE id = ? AND status = 'PENDING'
                    """, DbTime.ts(now), offerId);
            if (updated == 1) {
                Map<String, Object> details = offerDetails(offer);
                details.put("reason", "late_accept_after_expiry");
                orders.insertEvent(orderId, "OFFER_EXPIRED", null, null, actor.id(), actor.role(), details);
                scheduleRedispatch(orderId);
            }
            Map<String, Object> details = offerDetails(offer);
            details.put("offer_status", "EXPIRED");
            details.put("attempted_at", now.toString());
            return AcceptOutcome.failure(ApiException.conflict(ErrorCode.OFFER_EXPIRED,
                    "Offer expired before it was accepted; it has been marked EXPIRED", details));
        }

        if (order.status() != OrderStatus.READY || order.riderId() != null) {
            String terminalOfferStatus = order.status() == OrderStatus.CANCELLED ? "CANCELLED" : "REJECTED";
            markPendingOffer(offerId, terminalOfferStatus, now);
            Map<String, Object> details = offerDetails(offer);
            details.put("order_status", order.status().name());
            details.put("reason", "order_not_available");
            orders.insertEvent(orderId, "OFFER_" + terminalOfferStatus, null, null, actor.id(), actor.role(), details);
            Map<String, Object> errorDetails = offerDetails(offer);
            errorDetails.put("order_status", order.status().name());
            return AcceptOutcome.failure(ApiException.conflict(ErrorCode.ORDER_NOT_AVAILABLE,
                    "Order is no longer available for assignment", errorDetails));
        }

        // Step 4: lock the rider workload row and enforce capacity.
        List<RiderWorkload> workloads = jdbc.query("""
                        SELECT capacity, active_orders, is_active
                          FROM riders WHERE user_id = ? FOR UPDATE
                        """,
                (rs, rowNum) -> new RiderWorkload(rs.getInt("capacity"), rs.getInt("active_orders"),
                        rs.getBoolean("is_active")),
                riderId);
        if (workloads.isEmpty()) {
            return AcceptOutcome.failure(ApiException.notFound(ErrorCode.RIDER_NOT_FOUND, "Rider not found"));
        }
        RiderWorkload rider = workloads.getFirst();

        if (!rider.active()) {
            rejectForRedispatch(orderId, offerId, offer, actor, now, "rider_inactive");
            Map<String, Object> details = offerDetails(offer);
            details.put("reason", "rider_inactive");
            return AcceptOutcome.failure(ApiException.conflict(ErrorCode.ORDER_NOT_AVAILABLE,
                    "Rider is inactive and cannot accept offers", details));
        }

        if (rider.activeOrders() >= rider.capacity()) {
            // This offer can never be fulfilled by this rider; free the order's pending slot and
            // re-dispatch to the next nearest eligible rider after this transaction commits.
            rejectForRedispatch(orderId, offerId, offer, actor, now, "rider_at_capacity");
            Map<String, Object> details = offerDetails(offer);
            details.put("active_orders", rider.activeOrders());
            details.put("capacity", rider.capacity());
            details.put("reason", "rider_at_capacity");
            return AcceptOutcome.failure(ApiException.conflict(ErrorCode.RIDER_CAPACITY_FULL,
                    "Rider has reached capacity (" + rider.activeOrders() + "/" + rider.capacity() + ")", details));
        }

        // Step 5: atomic conditional updates. All guards are evaluated while holding the locks;
        // if any guard fails unexpectedly we roll back every partial change.
        int orderUpdated = jdbc.update("""
                UPDATE orders SET rider_id = ?, updated_at = ?
                 WHERE id = ? AND rider_id IS NULL AND status = 'READY'
                """, riderId, DbTime.ts(now), orderId);
        int riderUpdated = jdbc.update("""
                UPDATE riders SET active_orders = active_orders + 1, updated_at = ?
                 WHERE user_id = ? AND active_orders < capacity AND is_active = TRUE
                """, DbTime.ts(now), riderId);
        int offerUpdated = jdbc.update("""
                UPDATE dispatch_offers SET status = 'ACCEPTED', responded_at = ?
                 WHERE id = ? AND status = 'PENDING' AND expires_at > ?
                """, DbTime.ts(now), offerId, DbTime.ts(now));

        if (orderUpdated != 1 || riderUpdated != 1 || offerUpdated != 1) {
            // Defensive: locks make this unreachable in normal operation. Roll back all writes.
            txStatus.setRollbackOnly();
            String code;
            if (offerUpdated != 1) {
                code = ErrorCode.OFFER_EXPIRED;
            } else if (riderUpdated != 1) {
                code = ErrorCode.RIDER_CAPACITY_FULL;
            } else {
                code = ErrorCode.ORDER_NOT_AVAILABLE;
            }
            Map<String, Object> details = offerDetails(offer);
            details.put("reason", "conditional_update_guard_failed");
            return AcceptOutcome.failure(ApiException.conflict(code,
                    "Offer could not be accepted atomically; refresh and retry", details));
        }

        Map<String, Object> eventDetails = offerDetails(offer);
        eventDetails.put("active_orders", rider.activeOrders() + 1);
        eventDetails.put("capacity", rider.capacity());
        orders.insertEvent(orderId, "OFFER_ACCEPTED", OrderStatus.READY, OrderStatus.READY,
                actor.id(), actor.role(), eventDetails);

        OrderRow updatedOrder = orders.findById(orderId)
                .orElseThrow(() -> new IllegalStateException("Order disappeared during acceptance"));
        AfterCommit.run(() -> trackingService.publishOrderUpdate(orderId));

        AcceptResponse response = new AcceptResponse(
                offerId, orderId, riderId, "ACCEPTED", "ACCEPTED", updatedOrder.status().name(),
                updatedOrder.riderId(), updatedOrder.total(), updatedOrder.currency(),
                rider.activeOrders() + 1, rider.capacity(), true, now, offer.expiresAt(),
                orders.toResponse(updatedOrder));
        return AcceptOutcome.success(response);
    }

    // ---------------------------------------------------------------------
    // Reject
    // ---------------------------------------------------------------------

    /** Explicit rider rejection: marks the offer REJECTED and asynchronously re-offers the order. */
    public RejectResponse reject(UUID riderId, UUID offerId, CurrentUser actor) {
        RiderLocationService.authorizeRider(riderId, actor);
        RejectOutcome outcome = tx.execute(status -> rejectInTransaction(riderId, offerId, actor));
        if (outcome == null) {
            throw new IllegalStateException("Offer rejection transaction returned no outcome");
        }
        if (outcome.error() != null) {
            throw outcome.error();
        }
        return outcome.response();
    }

    private RejectOutcome rejectInTransaction(UUID riderId, UUID offerId, CurrentUser actor) {
        List<UUID> orderRefs = jdbc.queryForList(
                "SELECT order_id FROM dispatch_offers WHERE id = ?", UUID.class, offerId);
        if (orderRefs.isEmpty()) {
            return RejectOutcome.failure(notFoundOffer(offerId));
        }
        UUID orderId = orderRefs.getFirst();
        Optional<OrderRow> lockedOrder = orders.findByIdForUpdate(orderId);
        if (lockedOrder.isEmpty()) {
            return RejectOutcome.failure(notFoundOffer(offerId));
        }
        OrderRow order = lockedOrder.get();

        List<OfferRow> offerRows = jdbc.query(
                "SELECT " + OFFER_COLUMNS + " FROM dispatch_offers WHERE id = ? FOR UPDATE",
                DispatchService.OFFER_MAPPER, offerId);
        if (offerRows.isEmpty() || !offerRows.getFirst().riderId().equals(riderId)) {
            return RejectOutcome.failure(notFoundOffer(offerId));
        }
        OfferRow offer = offerRows.getFirst();
        Instant now = dbNow();

        if (!"PENDING".equals(offer.status())) {
            String code = "EXPIRED".equals(offer.status()) ? ErrorCode.OFFER_EXPIRED : ErrorCode.OFFER_ALREADY_HANDLED;
            Map<String, Object> details = offerDetails(offer);
            details.put("offer_status", offer.status());
            return RejectOutcome.failure(ApiException.conflict(code, "Offer has already been handled", details));
        }
        if (!offer.expiresAt().isAfter(now)) {
            markPendingOffer(offerId, "EXPIRED", now);
            Map<String, Object> details = offerDetails(offer);
            details.put("reason", "reject_after_expiry");
            orders.insertEvent(orderId, "OFFER_EXPIRED", null, null, actor.id(), actor.role(), details);
            scheduleRedispatch(orderId);
            Map<String, Object> errorDetails = offerDetails(offer);
            errorDetails.put("offer_status", "EXPIRED");
            return RejectOutcome.failure(ApiException.conflict(ErrorCode.OFFER_EXPIRED,
                    "Offer has already expired and was marked EXPIRED", errorDetails));
        }
        if (order.status() != OrderStatus.READY || order.riderId() != null) {
            String terminalOfferStatus = order.status() == OrderStatus.CANCELLED ? "CANCELLED" : "REJECTED";
            markPendingOffer(offerId, terminalOfferStatus, now);
            Map<String, Object> errorDetails = offerDetails(offer);
            errorDetails.put("order_status", order.status().name());
            return RejectOutcome.failure(ApiException.conflict(ErrorCode.ORDER_NOT_AVAILABLE,
                    "Order is no longer available", errorDetails));
        }

        int updated = jdbc.update("""
                UPDATE dispatch_offers SET status = 'REJECTED', responded_at = ?
                 WHERE id = ? AND status = 'PENDING'
                """, DbTime.ts(now), offerId);
        if (updated != 1) {
            return RejectOutcome.failure(ApiException.conflict(ErrorCode.OFFER_ALREADY_HANDLED,
                    "Offer was handled concurrently", offerDetails(offer)));
        }
        Map<String, Object> details = offerDetails(offer);
        details.put("reason", "rider_rejected");
        orders.insertEvent(orderId, "OFFER_REJECTED", null, null, actor.id(), actor.role(), details);
        scheduleRedispatch(orderId);

        RejectResponse response = new RejectResponse(offerId, orderId, riderId, "REJECTED", "REJECTED",
                order.status().name(), true);
        return RejectOutcome.success(response);
    }

    // ---------------------------------------------------------------------
    // Shared helpers
    // ---------------------------------------------------------------------

    /** The rider cannot fulfil this offer; persist the refusal and queue the next rider after commit. */
    private void rejectForRedispatch(UUID orderId, UUID offerId, OfferRow offer, CurrentUser actor,
                                     Instant now, String reason) {
        int updated = markPendingOffer(offerId, "REJECTED", now);
        if (updated == 1) {
            Map<String, Object> details = offerDetails(offer);
            details.put("reason", reason);
            details.put("actor_role", actor.role().name());
            orders.insertEvent(orderId, "OFFER_REJECTED", null, null, actor.id(), actor.role(), details);
        }
        scheduleRedispatch(orderId);
    }

    private int markPendingOffer(UUID offerId, String status, Instant now) {
        return jdbc.update("""
                UPDATE dispatch_offers SET status = CAST(? AS offer_status), responded_at = ?
                 WHERE id = ? AND status = 'PENDING'
                """, status, DbTime.ts(now), offerId);
    }

    /**
     * The enqueue runs after commit so the worker cannot observe a still-PENDING offer or an
     * uncommitted status change. If the order is not in a dispatchable state the worker skips it.
     */
    private void scheduleRedispatch(UUID orderId) {
        AfterCommit.run(() -> queue.enqueue(orderId));
    }

    private Map<String, Object> offerDetails(OfferRow offer) {
        Map<String, Object> details = new LinkedHashMap<>();
        details.put("offer_id", offer.id().toString());
        details.put("order_id", offer.orderId().toString());
        details.put("rider_id", offer.riderId().toString());
        details.put("expires_at", offer.expiresAt().toString());
        return details;
    }

    private static ApiException notFoundOffer(UUID offerId) {
        Map<String, Object> details = new LinkedHashMap<>();
        details.put("offer_id", offerId.toString());
        return new ApiException(HttpStatus.NOT_FOUND, ErrorCode.OFFER_NOT_FOUND,
                "Offer not found for this rider", details);
    }

    private Instant dbNow() {
        OffsetDateTime now = jdbc.queryForObject("SELECT now()", OffsetDateTime.class);
        return now == null ? Instant.now() : now.toInstant();
    }

    private static Instant toInstant(OffsetDateTime value) {
        return value == null ? null : value.toInstant();
    }

    public int offerTimeoutSeconds() {
        return properties.getDispatch().getOfferTimeoutSeconds();
    }

    private record RiderWorkload(int capacity, int activeOrders, boolean active) {
    }

    private record AcceptOutcome(AcceptResponse response, ApiException error) {
        static AcceptOutcome success(AcceptResponse response) {
            return new AcceptOutcome(response, null);
        }

        static AcceptOutcome failure(ApiException error) {
            return new AcceptOutcome(null, error);
        }
    }

    private record RejectOutcome(RejectResponse response, ApiException error) {
        static RejectOutcome success(RejectResponse response) {
            return new RejectOutcome(response, null);
        }

        static RejectOutcome failure(ApiException error) {
            return new RejectOutcome(null, error);
        }
    }
}
