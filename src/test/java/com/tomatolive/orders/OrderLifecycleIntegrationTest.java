package com.tomatolive.orders;

import com.fasterxml.jackson.databind.JsonNode;
import com.tomatolive.support.IntegrationTestBase;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * M1 + M2 — RBAC, validation envelopes, Idempotency-Key dedupe and the strict order state machine.
 */
class OrderLifecycleIntegrationTest extends IntegrationTestBase {

    @Test
    void duplicateIdempotencyKeyReturnsOriginalOrderEvenUnderConcurrency() throws Exception {
        Session customer = demoCustomer();
        Session restaurant = demoRestaurant();
        String key = "idem-" + UUID.randomUUID();

        // Sequential replay: same order id, header flags the replay, total is always present.
        HttpResult first = createOrder(customer, restaurant.id(), key);
        assertEquals(201, first.status(), first.body());
        assertEquals("false", first.header("Idempotency-Replayed"));
        assertEquals("PLACED", first.json().get("status").asText());
        assertEquals(0, first.json().get("total").decimalValue().compareTo(new BigDecimal("25.00")));
        String orderId = first.json().get("id").asText();

        HttpResult replay = createOrder(customer, restaurant.id(), key);
        assertEquals(201, replay.status(), replay.body());
        assertEquals("true", replay.header("Idempotency-Replayed"));
        assertEquals(orderId, replay.json().get("id").asText());
        assertEquals(0, replay.json().get("total").decimalValue().compareTo(new BigDecimal("25.00")));

        // Concurrent first submissions with one fresh key must still create exactly one order.
        String concurrentKey = "idem-race-" + UUID.randomUUID();
        int threads = 12;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch ready = new CountDownLatch(threads);
        CountDownLatch start = new CountDownLatch(1);
        try {
            List<Future<HttpResult>> futures = new ArrayList<>();
            for (int i = 0; i < threads; i++) {
                futures.add(pool.submit(() -> {
                    ready.countDown();
                    start.await(5, TimeUnit.SECONDS);
                    return createOrder(customer, restaurant.id(), concurrentKey);
                }));
            }
            assertTrue(ready.await(5, TimeUnit.SECONDS), "workers did not become ready");
            start.countDown();

            Set<String> ids = new HashSet<>();
            int created = 0;
            int replayed = 0;
            for (Future<HttpResult> future : futures) {
                HttpResult result = future.get(20, TimeUnit.SECONDS);
                assertEquals(201, result.status(), result.body());
                assertNotNull(result.json().get("id"));
                assertEquals("PLACED", result.json().get("status").asText());
                assertEquals(0, result.json().get("total").decimalValue().compareTo(new BigDecimal("25.00")));
                ids.add(result.json().get("id").asText());
                if ("false".equals(result.header("Idempotency-Replayed"))) {
                    created++;
                } else if ("true".equals(result.header("Idempotency-Replayed"))) {
                    replayed++;
                }
            }
            assertEquals(1, ids.size(), "all concurrent duplicates must resolve to one order id");
            assertEquals(1, created, "exactly one concurrent request may create the order");
            assertEquals(threads - 1, replayed, "all other concurrent requests must be replays");

            Integer rows = jdbc.queryForObject(
                    "SELECT COUNT(*) FROM orders WHERE customer_id = ? AND idempotency_key = ?",
                    Integer.class, customer.id(), concurrentKey);
            assertEquals(1, rows, "the database must contain exactly one idempotent order");
        } finally {
            pool.shutdownNow();
        }

        // Missing Idempotency-Key is rejected through the uniform envelope.
        HttpResult missingKey = post("/api/orders", customer.token(), orderBody(restaurant.id()));
        assertEquals(400, missingKey.status());
        assertEquals("VALIDATION_ERROR", missingKey.errorCode());
    }

    @Test
    void stateMachineRequiresVerifiedPaymentAndRejectsIllegalTransitions() {
        Session customer = demoCustomer();
        Session restaurant = demoRestaurant();
        Session admin = demoAdmin();
        String orderId = createPlacedOrder(customer, restaurant.id(), "state-" + UUID.randomUUID());

        // PLACED -> ACCEPTED is gated strictly on a verified payment.succeeded webhook.
        HttpResult unpaidAccept = changeStatus(restaurant, orderId, "ACCEPTED");
        assertEquals(409, unpaidAccept.status(), unpaidAccept.body());
        assertEquals("PAYMENT_NOT_VERIFIED", unpaidAccept.errorCode());

        payOrder(orderId);
        HttpResult paidOrder = get("/api/orders/" + orderId, customer.token());
        assertEquals(200, paidOrder.status());
        assertEquals("SUCCEEDED", paidOrder.json().get("payment_status").asText());

        HttpResult accepted = changeStatus(restaurant, orderId, "ACCEPTED");
        assertEquals(200, accepted.status(), accepted.body());
        assertEquals("ACCEPTED", accepted.json().get("status").asText());

        // ACCEPTED -> DELIVERED is illegal even for an admin (authorised role, wrong state).
        HttpResult skipToDelivered = changeStatus(admin, orderId, "DELIVERED");
        assertEquals(409, skipToDelivered.status(), skipToDelivered.body());
        assertEquals("ILLEGAL_TRANSITION", skipToDelivered.errorCode());

        // A customer cannot move the order to READY.
        HttpResult forbidden = changeStatus(customer, orderId, "READY");
        assertEquals(403, forbidden.status(), forbidden.body());
        assertEquals("FORBIDDEN", forbidden.errorCode());

        HttpResult ready = changeStatus(restaurant, orderId, "READY");
        assertEquals(200, ready.status(), ready.body());
        assertEquals("READY", ready.json().get("status").asText());

        // Going backwards is rejected with 409.
        HttpResult backwards = changeStatus(restaurant, orderId, "ACCEPTED");
        assertEquals(409, backwards.status(), backwards.body());
        assertEquals("ILLEGAL_TRANSITION", backwards.errorCode());

        // Safe cancellation is allowed before PICKED_UP.
        HttpResult cancelled = changeStatus(customer, orderId, "CANCELLED");
        assertEquals(200, cancelled.status(), cancelled.body());
        assertEquals("CANCELLED", cancelled.json().get("status").asText());
        assertNotNull(cancelled.json().get("cancelled_at"));

        HttpResult cancelAgain = changeStatus(customer, orderId, "CANCELLED");
        assertEquals(409, cancelAgain.status(), cancelAgain.body());
        assertEquals("ILLEGAL_TRANSITION", cancelAgain.errorCode());

        HttpResult revive = changeStatus(admin, orderId, "PICKED_UP");
        assertEquals(409, revive.status(), revive.body());
        assertEquals("ILLEGAL_TRANSITION", revive.errorCode());

        // The order JSON contract is stable on reads too.
        HttpResult fetched = get("/api/orders/" + orderId, customer.token());
        assertEquals(200, fetched.status());
        assertEquals(orderId, fetched.json().get("id").asText());
        assertEquals("CANCELLED", fetched.json().get("status").asText());
        assertEquals(0, fetched.json().get("total").decimalValue().compareTo(new BigDecimal("25.00")));
    }

    @Test
    void authRbacAndValidationFailuresUseUniformErrorEnvelope() {
        Session customer = demoCustomer();
        Session restaurant = demoRestaurant();

        // Missing authentication -> 401 envelope.
        HttpResult anonymous = get("/api/orders/" + UUID.randomUUID(), null);
        assertEquals(401, anonymous.status(), anonymous.body());
        assertEquals("UNAUTHORIZED", anonymous.errorCode());
        assertTrue(anonymous.json().get("error").has("message"));

        // Self-registration cannot create ADMIN accounts.
        Map<String, Object> adminRegistration = new LinkedHashMap<>();
        adminRegistration.put("role", "admin");
        adminRegistration.put("email", "self-admin-" + UUID.randomUUID() + "@tomatolive.test");
        adminRegistration.put("password", DEMO_PASSWORD);
        adminRegistration.put("full_name", "Self Admin");
        HttpResult adminResult = post("/api/auth/register", null, adminRegistration);
        assertEquals(403, adminResult.status(), adminResult.body());
        assertEquals("FORBIDDEN", adminResult.errorCode());

        // Strict bean validation returns field details.
        Map<String, Object> invalidRegistration = new LinkedHashMap<>();
        invalidRegistration.put("role", "rider");
        invalidRegistration.put("email", "not-an-email");
        invalidRegistration.put("password", "short");
        invalidRegistration.put("full_name", "");
        invalidRegistration.put("capacity", 0);
        HttpResult invalid = post("/api/auth/register", null, invalidRegistration);
        assertEquals(400, invalid.status(), invalid.body());
        assertEquals("VALIDATION_ERROR", invalid.errorCode());
        assertTrue(invalid.json().get("error").get("details").isArray());
        assertTrue(invalid.json().get("error").get("details").size() >= 3);

        // Wrong credentials are indistinguishable and use INVALID_CREDENTIALS.
        HttpResult badLogin = post("/api/auth/login", null,
                Map.of("email", CUSTOMER_EMAIL, "password", "WrongPassword1!"));
        assertEquals(401, badLogin.status());
        assertEquals("INVALID_CREDENTIALS", badLogin.errorCode());

        // Object-level authorisation: another customer cannot read this order.
        String orderId = createPlacedOrder(customer, restaurant.id(), "owner-" + UUID.randomUUID());
        Map<String, Object> otherCustomer = new LinkedHashMap<>();
        otherCustomer.put("role", "customer");
        otherCustomer.put("email", "other-" + UUID.randomUUID() + "@tomatolive.test");
        otherCustomer.put("password", DEMO_PASSWORD);
        otherCustomer.put("full_name", "Other Customer");
        HttpResult registered = post("/api/auth/register", null, otherCustomer);
        assertEquals(201, registered.status(), registered.body());
        String otherToken = registered.json().get("token").asText();
        assertNotEquals(customer.token(), otherToken);
        JsonNode otherActor = registered.json();
        assertNotNull(otherActor.get("access_token"));
        assertEquals(otherActor.get("id").asText(), otherActor.get("customer_id").asText());

        HttpResult forbiddenRead = get("/api/orders/" + orderId, otherToken);
        assertEquals(403, forbiddenRead.status(), forbiddenRead.body());
        assertEquals("FORBIDDEN", forbiddenRead.errorCode());
    }
}
