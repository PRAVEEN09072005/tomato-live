package com.tomatolive.dispatch;

import com.tomatolive.config.TomatoProperties;
import com.tomatolive.orders.OrderRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * M4 — background dispatch loops. Nothing here runs on an HTTP worker thread.
 *
 * <ul>
 *   <li>{@link #drainQueue()} pops Redis dispatch jobs and attempts an offer.</li>
 *   <li>{@link #expireOverdueOffers()} marks PENDING offers past {@code expires_at} as EXPIRED
 *       and re-enqueues their orders for the next rider.</li>
 *   <li>{@link #requeueStrandedOrders()} recovers READY orders that have no pending offer
 *       (e.g. no rider was online, or the process died between enqueue and dequeue).</li>
 * </ul>
 */
@Component
public class DispatchWorker {

    private static final Logger log = LoggerFactory.getLogger(DispatchWorker.class);
    private static final int MAX_JOBS_PER_TICK = 500;

    private final JdbcTemplate jdbc;
    private final OrderRepository orders;
    private final DispatchQueue queue;
    private final DispatchService dispatchService;
    private final TomatoProperties properties;

    public DispatchWorker(JdbcTemplate jdbc, OrderRepository orders, DispatchQueue queue,
                          DispatchService dispatchService, TomatoProperties properties) {
        this.jdbc = jdbc;
        this.orders = orders;
        this.queue = queue;
        this.dispatchService = dispatchService;
        this.properties = properties;
    }

    /** Drains the Redis list; each order is dispatched in its own transaction. */
    @Scheduled(fixedDelayString = "${tomato.dispatch.poll-interval-ms:150}")
    public void drainQueue() {
        if (!properties.getDispatch().isEnabled()) {
            return;
        }
        for (int processed = 0; processed < MAX_JOBS_PER_TICK; processed++) {
            UUID orderId = queue.dequeue();
            if (orderId == null) {
                return;
            }
            try {
                DispatchResult result = dispatchService.dispatchOrder(orderId);
                if (result.offered()) {
                    log.debug("Order {} offered to rider {} (offer {})", orderId, result.riderId(), result.offerId());
                }
            } catch (RuntimeException ex) {
                // The retry scanner will re-enqueue READY orders; avoid a hot loop here.
                log.error("Async dispatch failed for order {}; it will be retried by the scanner", orderId, ex);
            }
        }
    }

    /**
     * Expires overdue PENDING offers atomically and enqueues re-dispatch. A single UPDATE ...
     * RETURNING statement commits immediately (auto-commit) before Redis is touched, so the
     * partial unique index slot is free before the next offer is attempted.
     */
    @Scheduled(fixedDelayString = "${tomato.dispatch.expiry-interval-ms:200}")
    public void expireOverdueOffers() {
        if (!properties.getDispatch().isEnabled()) {
            return;
        }
        List<ExpiredOffer> expired = jdbc.query("""
                UPDATE dispatch_offers
                   SET status = 'EXPIRED', responded_at = now()
                 WHERE status = 'PENDING' AND expires_at <= now()
                RETURNING id, order_id, rider_id
                """,
                (rs, rowNum) -> new ExpiredOffer(
                        rs.getObject("id", UUID.class),
                        rs.getObject("order_id", UUID.class),
                        rs.getObject("rider_id", UUID.class)));
        for (ExpiredOffer offer : expired) {
            try {
                Map<String, Object> details = new LinkedHashMap<>();
                details.put("offer_id", offer.offerId().toString());
                details.put("rider_id", offer.riderId().toString());
                details.put("reason", "offer_timeout");
                orders.insertEvent(offer.orderId(), "OFFER_EXPIRED", null, null, null, null, details);
                queue.enqueue(offer.orderId());
                log.debug("Offer {} for order {} expired; re-dispatch enqueued",
                        offer.offerId(), offer.orderId());
            } catch (RuntimeException ex) {
                log.error("Failed to process expiry of offer {} for order {}", offer.offerId(), offer.orderId(), ex);
                queue.enqueue(offer.orderId());
            }
        }
    }

    /**
     * Recovers READY, unassigned orders without a pending offer. This covers "no rider online"
     * and crash recovery; enqueue is deduplicated by the queue's Redis SET marker.
     */
    @Scheduled(fixedDelayString = "${tomato.dispatch.retry-scan-interval-ms:1000}")
    public void requeueStrandedOrders() {
        if (!properties.getDispatch().isEnabled()) {
            return;
        }
        List<UUID> orderIds = jdbc.queryForList("""
                SELECT o.id
                  FROM orders o
                 WHERE o.status = 'READY'
                   AND o.rider_id IS NULL
                   AND o.ready_at IS NOT NULL
                   AND o.ready_at > now() - make_interval(mins => CAST(? AS integer))
                   AND NOT EXISTS (
                       SELECT 1 FROM dispatch_offers f
                        WHERE f.order_id = o.id AND f.status = 'PENDING'
                   )
                 ORDER BY o.ready_at ASC
                 LIMIT 200
                """, UUID.class, properties.getDispatch().getRetryWindowMinutes());
        for (UUID orderId : orderIds) {
            queue.enqueue(orderId);
        }
    }

    private record ExpiredOffer(UUID offerId, UUID orderId, UUID riderId) {
    }
}
