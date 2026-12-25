package com.tomatolive.dispatch;

import com.fasterxml.jackson.databind.JsonNode;
import com.tomatolive.support.IntegrationTestBase;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * M4 — asynchronous dispatch, transactional offer acceptance, capacity limits and expiry.
 */
class DispatchConcurrencyIntegrationTest extends IntegrationTestBase {

    @Autowired
    private DispatchWorker dispatchWorker;

    private String offerStatus(UUID offerId) {
        return jdbc.queryForObject(
                "SELECT status::text FROM dispatch_offers WHERE id = ?", String.class, offerId);
    }

    private int activeOrders(UUID riderId) {
        return jdbc.queryForObject(
                "SELECT active_orders FROM riders WHERE user_id = ?", Integer.class, riderId);
    }

    @Test
    void readyEnqueuesAsynchronouslyAndParallelAcceptHasExactlyOneWinner() throws Exception {
        Session customer = demoCustomer();
        Session restaurant = demoRestaurant();
        Session rider = demoRider();
        pingRiderOk(rider, RESTAURANT_LAT + 0.001, RESTAURANT_LNG + 0.001);

        String orderId = createReadyOrder(customer, restaurant, "race-" + UUID.randomUUID());
        UUID orderUuid = UUID.fromString(orderId);

        // READY must only enqueue. Because the scheduled poller is parked in tests, no offer can
        // exist until the worker explicitly drains the queue.
        HttpResult beforeWorker = get("/api/riders/" + rider.id() + "/offers", rider.token());
        assertEquals(200, beforeWorker.status(), beforeWorker.body());
        assertEquals(0, beforeWorker.json().get("offers").size(),
                "HTTP READY handler must not dispatch synchronously");
        assertEquals(0, jdbc.queryForObject(
                "SELECT COUNT(*) FROM dispatch_offers WHERE order_id = ?", Integer.class, orderUuid));
        assertTrue(redis.opsForList().size("dispatch:queue") >= 1, "READY must enqueue to Redis");

        dispatchWorker.drainQueue();

        JsonNode offer = firstOfferFor(rider, orderId);
        assertNotNull(offer, "async worker must create an offer for the nearest online rider");
        assertEquals(orderId, offer.get("order_id").asText());
        String offerId = offer.get("offer_id").asText();
        assertEquals("PENDING", offer.get("status").asText());
        assertTrue(offer.get("expires_in_seconds").asLong() > 0);

        // Fire 16 simultaneous accepts for the same offer.
        int threads = 16;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch ready = new CountDownLatch(threads);
        CountDownLatch start = new CountDownLatch(1);
        try {
            List<Future<HttpResult>> futures = new ArrayList<>();
            for (int i = 0; i < threads; i++) {
                futures.add(pool.submit(() -> {
                    ready.countDown();
                    start.await(5, TimeUnit.SECONDS);
                    return post("/api/riders/" + rider.id() + "/offers/" + offerId + "/accept",
                            rider.token(), null);
                }));
            }
            assertTrue(ready.await(5, TimeUnit.SECONDS));
            start.countDown();

            List<HttpResult> results = new ArrayList<>();
            for (Future<HttpResult> future : futures) {
                results.add(future.get(20, TimeUnit.SECONDS));
            }

            List<HttpResult> winners = results.stream().filter(r -> r.status() == 200).toList();
            List<HttpResult> losers = results.stream().filter(r -> r.status() != 200).toList();
            assertEquals(1, winners.size(), () -> "expected exactly one winner: " + results);
            assertEquals(threads - 1, losers.size());
            for (HttpResult loser : losers) {
                assertEquals(409, loser.status(), loser.body());
                assertEquals("OFFER_ALREADY_HANDLED", loser.errorCode(), loser.body());
            }

            JsonNode winner = winners.getFirst().json();
            assertEquals("ACCEPTED", winner.get("status").asText());
            assertEquals("READY", winner.get("order").get("status").asText());
            assertEquals(rider.id().toString(), winner.get("order").get("rider_id").asText());
            assertEquals(rider.id().toString(), winner.get("order_rider_id").asText());
            assertTrue(winner.get("assigned").asBoolean());
        } finally {
            pool.shutdownNow();
        }

        // Database invariants: one accepted offer, one assignment, one unit of capacity consumed.
        assertEquals("ACCEPTED", offerStatus(UUID.fromString(offerId)));
        assertEquals(1, activeOrders(rider.id()));
        assertEquals(rider.id(), jdbc.queryForObject(
                "SELECT rider_id FROM orders WHERE id = ?", UUID.class, orderUuid));
        assertEquals(1, jdbc.queryForObject(
                "SELECT COUNT(*) FROM dispatch_offers WHERE order_id = ? AND status = 'ACCEPTED'",
                Integer.class, orderUuid));
        assertEquals(1, jdbc.queryForObject(
                "SELECT COUNT(*) FROM order_events WHERE order_id = ? AND event_type = 'OFFER_ACCEPTED'",
                Integer.class, orderUuid));

        // The rider inbox no longer advertises the consumed offer.
        assertNull(firstOfferFor(rider, orderId));
    }

    @Test
    void capacityLimitPreventsOverflowWhenTwoOffersAreAcceptedConcurrently() throws Exception {
        Session customer = demoCustomer();
        Session restaurant = demoRestaurant();
        Session rider = demoRider();
        jdbc.update("UPDATE riders SET capacity = 1 WHERE user_id = ?", rider.id());
        pingRiderOk(rider, RESTAURANT_LAT + 0.001, RESTAURANT_LNG + 0.001);

        String orderA = createReadyOrder(customer, restaurant, "cap-a-" + UUID.randomUUID());
        String orderB = createReadyOrder(customer, restaurant, "cap-b-" + UUID.randomUUID());
        dispatchWorker.drainQueue();

        JsonNode offerA = firstOfferFor(rider, orderA);
        JsonNode offerB = firstOfferFor(rider, orderB);
        assertNotNull(offerA, "first order should be offered while rider has spare capacity");
        assertNotNull(offerB, "second order may also be offered before capacity is consumed");
        assertEquals(0, activeOrders(rider.id()), "offers alone must not consume capacity");

        String offerAId = offerA.get("offer_id").asText();
        String offerBId = offerB.get("offer_id").asText();
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<HttpResult> acceptA = pool.submit(() -> {
                start.await(5, TimeUnit.SECONDS);
                return post("/api/riders/" + rider.id() + "/offers/" + offerAId + "/accept",
                        rider.token(), null);
            });
            Future<HttpResult> acceptB = pool.submit(() -> {
                start.await(5, TimeUnit.SECONDS);
                return post("/api/riders/" + rider.id() + "/offers/" + offerBId + "/accept",
                        rider.token(), null);
            });
            start.countDown();
            List<HttpResult> results = List.of(acceptA.get(20, TimeUnit.SECONDS),
                    acceptB.get(20, TimeUnit.SECONDS));

            List<HttpResult> winners = results.stream().filter(r -> r.status() == 200).toList();
            List<HttpResult> losers = results.stream().filter(r -> r.status() == 409).toList();
            assertEquals(1, winners.size(), () -> "expected one winner: " + results);
            assertEquals(1, losers.size(), () -> "expected one capacity loser: " + results);
            assertEquals("RIDER_CAPACITY_FULL", losers.getFirst().errorCode(), losers.getFirst().body());
        } finally {
            pool.shutdownNow();
        }

        // Capacity never overflows: active_orders == capacity == 1.
        assertEquals(1, activeOrders(rider.id()));
        assertEquals(1, jdbc.queryForObject(
                "SELECT capacity FROM riders WHERE user_id = ?", Integer.class, rider.id()));
        assertEquals(1, jdbc.queryForObject(
                "SELECT COUNT(*) FROM orders WHERE rider_id = ?", Integer.class, rider.id()));
        assertEquals(1, jdbc.queryForObject("""
                SELECT COUNT(*) FROM dispatch_offers
                 WHERE rider_id = ? AND status = 'ACCEPTED'
                """, Integer.class, rider.id()));
        assertEquals(1, jdbc.queryForObject("""
                SELECT COUNT(*) FROM dispatch_offers
                 WHERE rider_id = ? AND status = 'REJECTED'
                """, Integer.class, rider.id()));

        String winningOrderId = jdbc.queryForObject(
                "SELECT id::text FROM orders WHERE rider_id = ?", String.class, rider.id());
        String losingOrderId = winningOrderId.equals(orderA) ? orderB : orderA;
        assertNull(jdbc.queryForObject(
                "SELECT rider_id FROM orders WHERE id = ?", UUID.class, UUID.fromString(losingOrderId)));
        assertEquals("READY", jdbc.queryForObject(
                "SELECT status::text FROM orders WHERE id = ?", String.class, UUID.fromString(losingOrderId)));

        // The capacity refusal was persisted and queued for redispatch. With only this rider
        // already offered the losing order, the worker must leave it safely unassigned.
        dispatchWorker.drainQueue();
        assertNull(jdbc.queryForObject(
                "SELECT rider_id FROM orders WHERE id = ?", UUID.class, UUID.fromString(losingOrderId)));
        assertEquals(0, get("/api/riders/" + rider.id() + "/offers", rider.token()).json().get("offers").size());

        // A late retry of the rejected offer conflicts instead of double-assigning.
        String losingOfferId = jdbc.queryForObject("""
                SELECT id::text FROM dispatch_offers
                 WHERE order_id = ? AND status = 'REJECTED'
                """, String.class, UUID.fromString(losingOrderId));
        HttpResult retryRejected = post("/api/riders/" + rider.id() + "/offers/" + losingOfferId + "/accept",
                rider.token(), null);
        assertEquals(409, retryRejected.status(), retryRejected.body());
        assertEquals("OFFER_ALREADY_HANDLED", retryRejected.errorCode());

        // Completing the winning delivery releases capacity with GREATEST(active_orders - 1, 0).
        HttpResult pickedUp = changeStatus(rider, winningOrderId, "PICKED_UP");
        assertEquals(200, pickedUp.status(), pickedUp.body());
        // Cancellation is no longer safe after PICKED_UP.
        HttpResult cancelAfterPickup = changeStatus(customer, winningOrderId, "CANCELLED");
        assertEquals(409, cancelAfterPickup.status(), cancelAfterPickup.body());
        assertEquals("ILLEGAL_TRANSITION", cancelAfterPickup.errorCode());

        HttpResult delivered = changeStatus(rider, winningOrderId, "DELIVERED");
        assertEquals(200, delivered.status(), delivered.body());
        assertEquals("DELIVERED", delivered.json().get("status").asText());
        assertEquals(0, activeOrders(rider.id()));
    }

    @Test
    void acceptAfterThirtySecondTimeoutMarksOfferExpiredAndReoffersToNextRider() {
        Session customer = demoCustomer();
        Session restaurant = demoRestaurant();
        Session rider1 = demoRider();
        pingRiderOk(rider1, RESTAURANT_LAT, RESTAURANT_LNG);

        Session rider2 = registerRider("rider-two-" + UUID.randomUUID() + "@tomatolive.test", 1);
        pingRiderOk(rider2, RESTAURANT_LAT + 0.004, RESTAURANT_LNG + 0.004);

        String orderId = createReadyOrder(customer, restaurant, "timeout-" + UUID.randomUUID());
        UUID orderUuid = UUID.fromString(orderId);
        dispatchWorker.drainQueue();

        // Nearest rider receives the first offer; the farther rider must not.
        JsonNode offer1 = firstOfferFor(rider1, orderId);
        assertNotNull(offer1, "nearest rider should receive the offer first");
        assertNull(firstOfferFor(rider2, orderId), "only one pending offer may exist per order");
        String offer1Id = offer1.get("offer_id").asText();

        Double configuredWindow = jdbc.queryForObject("""
                SELECT EXTRACT(EPOCH FROM (expires_at - created_at))
                  FROM dispatch_offers WHERE id = ?
                """, Double.class, UUID.fromString(offer1Id));
        assertNotNull(configuredWindow);
        assertEquals(30.0, configuredWindow, 1.0, "offer must expire 30 seconds after creation");

        // Simulate the 30 second window elapsing without making the suite sleep for 30s.
        jdbc.update("UPDATE dispatch_offers SET expires_at = now() - interval '1 second' WHERE id = ?",
                UUID.fromString(offer1Id));
        assertEquals(0, get("/api/riders/" + rider1.id() + "/offers", rider1.token())
                .json().get("offers").size(), "expired offers disappear from the inbox");

        // Late accept after the deadline must be rejected and persist EXPIRED.
        HttpResult late = post("/api/riders/" + rider1.id() + "/offers/" + offer1Id + "/accept",
                rider1.token(), null);
        assertEquals(409, late.status(), late.body());
        assertEquals("OFFER_EXPIRED", late.errorCode());
        assertEquals("EXPIRED", offerStatus(UUID.fromString(offer1Id)));
        assertNotNull(jdbc.queryForObject(
                "SELECT responded_at FROM dispatch_offers WHERE id = ?", Timestamp.class, UUID.fromString(offer1Id)));
        assertNull(jdbc.queryForObject("SELECT rider_id FROM orders WHERE id = ?", UUID.class, orderUuid));
        assertEquals("READY", jdbc.queryForObject("SELECT status::text FROM orders WHERE id = ?",
                String.class, orderUuid));
        assertEquals(0, activeOrders(rider1.id()));
        assertEquals(0, activeOrders(rider2.id()));

        // The late-accept transaction committed EXPIRED and enqueued a redispatch post-commit.
        dispatchWorker.drainQueue();
        JsonNode offer2 = firstOfferFor(rider2, orderId);
        assertNotNull(offer2, "expired offer must be re-offered to the next eligible rider");
        assertNotEquals(offer1Id, offer2.get("offer_id").asText());
        assertNull(firstOfferFor(rider1, orderId), "the previously expired rider is skipped");

        // The next rider can accept the re-offered order within its own 30 second window.
        HttpResult accepted = post("/api/riders/" + rider2.id() + "/offers/" + offer2.get("offer_id").asText()
                + "/accept", rider2.token(), null);
        assertEquals(200, accepted.status(), accepted.body());
        assertEquals(rider2.id().toString(), accepted.json().get("order").get("rider_id").asText());
        assertEquals(1, activeOrders(rider2.id()));
        assertEquals(0, activeOrders(rider1.id()));
        assertEquals(2, jdbc.queryForObject(
                "SELECT COUNT(*) FROM dispatch_offers WHERE order_id = ?", Integer.class, orderUuid));
    }

    @Test
    void safeCancellationBeforePickupReleasesCapacityAndCancelsPendingOffers() {
        Session customer = demoCustomer();
        Session restaurant = demoRestaurant();
        Session rider = demoRider();
        pingRiderOk(rider, RESTAURANT_LAT + 0.001, RESTAURANT_LNG + 0.001);

        // Assigned order: accepting consumes one unit of capacity.
        String assignedOrder = createReadyOrder(customer, restaurant, "cancel-assigned-" + UUID.randomUUID());
        dispatchWorker.drainQueue();
        JsonNode offer = firstOfferFor(rider, assignedOrder);
        assertNotNull(offer);
        String offerId = offer.get("offer_id").asText();
        HttpResult accepted = post("/api/riders/" + rider.id() + "/offers/" + offerId + "/accept",
                rider.token(), null);
        assertEquals(200, accepted.status(), accepted.body());
        assertEquals(1, activeOrders(rider.id()));

        HttpResult cancelled = changeStatus(customer, assignedOrder, "CANCELLED");
        assertEquals(200, cancelled.status(), cancelled.body());
        assertEquals("CANCELLED", cancelled.json().get("status").asText());
        assertEquals(0, activeOrders(rider.id()), "safe cancellation must release rider capacity");

        // A second READY order whose offer is still PENDING: cancellation cancels the offer
        // and a subsequent accept is rejected.
        String pendingOrder = createReadyOrder(customer, restaurant, "cancel-pending-" + UUID.randomUUID());
        dispatchWorker.drainQueue();
        JsonNode pendingOffer = firstOfferFor(rider, pendingOrder);
        assertNotNull(pendingOffer);
        String pendingOfferId = pendingOffer.get("offer_id").asText();

        HttpResult cancelPending = changeStatus(customer, pendingOrder, "CANCELLED");
        assertEquals(200, cancelPending.status(), cancelPending.body());
        assertEquals("CANCELLED", offerStatus(UUID.fromString(pendingOfferId)));
        assertEquals(0, activeOrders(rider.id()));

        HttpResult acceptCancelledOffer = post("/api/riders/" + rider.id() + "/offers/" + pendingOfferId
                + "/accept", rider.token(), null);
        assertEquals(409, acceptCancelledOffer.status(), acceptCancelledOffer.body());
        assertEquals("OFFER_ALREADY_HANDLED", acceptCancelledOffer.errorCode());
        assertNull(jdbc.queryForObject("SELECT rider_id FROM orders WHERE id = ?",
                UUID.class, UUID.fromString(pendingOrder)));
    }
}
