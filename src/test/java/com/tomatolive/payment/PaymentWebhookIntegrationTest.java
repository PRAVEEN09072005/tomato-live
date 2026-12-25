package com.tomatolive.payment;

import com.tomatolive.support.IntegrationTestBase;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * M6 — raw-body HMAC verification, timestamp skew, event deduplication and payment gating.
 */
class PaymentWebhookIntegrationTest extends IntegrationTestBase {

    private byte[] json(Object value) {
        try {
            return objectMapper.writeValueAsBytes(value);
        } catch (IOException ex) {
            throw new IllegalStateException(ex);
        }
    }

    private Map<String, Object> succeededEvent(String eventId, UUID orderId) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("event_id", eventId);
        payload.put("type", "payment.succeeded");
        payload.put("order_id", orderId.toString());
        payload.put("payment_reference", "pay_" + eventId);
        return payload;
    }

    @Test
    void forgedStaleAndReplayedWebhooksAreHandledSecurely() {
        Session customer = demoCustomer();
        Session restaurant = demoRestaurant();
        UUID orderId = UUID.fromString(createPlacedOrder(customer, restaurant.id(), "pay-" + UUID.randomUUID()));

        String eventId = "evt-" + UUID.randomUUID();
        byte[] body = json(succeededEvent(eventId, orderId));
        long now = Instant.now().getEpochSecond();

        // Missing signature header.
        HttpResult missing = postRaw("/api/payments/webhook", body, "Content-Type", "application/json");
        assertEquals(401, missing.status(), missing.body());
        assertEquals("INVALID_SIGNATURE", missing.errorCode());

        // Forged signature computed with the wrong secret.
        HttpResult forged = sendSignedWebhook(body, now, "whsec_wrong_secret");
        assertEquals(401, forged.status(), forged.body());
        assertEquals("INVALID_SIGNATURE", forged.errorCode());

        // Header with v1 computed correctly for a different body (tampered payload).
        byte[] tampered = json(Map.of(
                "event_id", eventId,
                "type", "payment.succeeded",
                "order_id", orderId.toString(),
                "payment_reference", "attacker-changed-reference"));
        HttpResult tamperedResult = postRaw("/api/payments/webhook", tampered,
                "Content-Type", "application/json",
                "X-Signature", hmacSignature(body, now, WEBHOOK_SECRET));
        assertEquals(401, tamperedResult.status(), tamperedResult.body());
        assertEquals("INVALID_SIGNATURE", tamperedResult.errorCode());

        // Malformed signature header.
        HttpResult malformed = postRaw("/api/payments/webhook", body,
                "Content-Type", "application/json", "X-Signature", "t=not-a-number,v1=abc");
        assertEquals(401, malformed.status(), malformed.body());
        assertEquals("INVALID_SIGNATURE", malformed.errorCode());

        // Correctly signed but older than the 300 second tolerance.
        HttpResult stale = sendSignedWebhook(body, now - 301, WEBHOOK_SECRET);
        assertEquals(401, stale.status(), stale.body());
        assertEquals("STALE_WEBHOOK", stale.errorCode());

        // Correctly signed but too far in the future.
        HttpResult future = sendSignedWebhook(body, now + 301, WEBHOOK_SECRET);
        assertEquals(401, future.status(), future.body());
        assertEquals("STALE_WEBHOOK", future.errorCode());

        // None of the rejected deliveries may touch the database.
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM payment_events", Integer.class));
        assertEquals("PENDING", paymentStatus(orderId));

        // The order still cannot be ACCEPTED without a verified payment.succeeded.
        HttpResult blocked = changeStatus(restaurant, orderId.toString(), "ACCEPTED");
        assertEquals(409, blocked.status(), blocked.body());
        assertEquals("PAYMENT_NOT_VERIFIED", blocked.errorCode());

        // Authentic delivery.
        HttpResult accepted = sendSignedWebhook(body, now, WEBHOOK_SECRET);
        assertEquals(200, accepted.status(), accepted.body());
        assertFalse(accepted.json().get("duplicate").asBoolean());
        assertEquals("PROCESSED", accepted.json().get("result").asText());
        assertEquals(eventId, accepted.json().get("event_id").asText());
        assertEquals("SUCCEEDED", accepted.json().get("payment_status").asText());
        assertEquals("SUCCEEDED", paymentStatus(orderId));
        assertEquals(1, jdbc.queryForObject(
                "SELECT COUNT(*) FROM order_events WHERE order_id = ? AND event_type = 'PAYMENT_SUCCEEDED'",
                Integer.class, orderId));

        // Replaying the identical event is acknowledged but never re-applied.
        HttpResult replay = sendSignedWebhook(body, now, WEBHOOK_SECRET);
        assertEquals(200, replay.status(), replay.body());
        assertTrue(replay.json().get("duplicate").asBoolean());
        assertEquals("DUPLICATE", replay.json().get("result").asText());
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM payment_events", Integer.class));
        assertEquals(1, jdbc.queryForObject(
                "SELECT COUNT(*) FROM order_events WHERE order_id = ? AND event_type = 'PAYMENT_SUCCEEDED'",
                Integer.class, orderId));

        // Verified payment unblocks PLACED -> ACCEPTED.
        HttpResult restaurantAccept = changeStatus(restaurant, orderId.toString(), "ACCEPTED");
        assertEquals(200, restaurantAccept.status(), restaurantAccept.body());
        assertEquals("ACCEPTED", restaurantAccept.json().get("status").asText());

        // Re-signing the same event_id (fresh timestamp) still deduplicates by event_id.
        HttpResult resignedReplay = sendSignedWebhook(body, now + 1, WEBHOOK_SECRET);
        assertEquals(200, resignedReplay.status(), resignedReplay.body());
        assertTrue(resignedReplay.json().get("duplicate").asBoolean());
        assertEquals("ACCEPTED", orderStatus(orderId));
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM payment_events", Integer.class));

        // Other authentic event types are recorded but ignored for order state.
        Map<String, Object> unrelated = new LinkedHashMap<>();
        unrelated.put("event_id", "evt-created-" + UUID.randomUUID());
        unrelated.put("type", "payment.created");
        unrelated.put("order_id", orderId.toString());
        byte[] unrelatedBody = json(unrelated);
        HttpResult ignored = sendSignedWebhook(unrelatedBody, Instant.now().getEpochSecond(), WEBHOOK_SECRET);
        assertEquals(200, ignored.status(), ignored.body());
        assertFalse(ignored.json().get("duplicate").asBoolean());
        assertEquals("IGNORED", ignored.json().get("result").asText());
        assertEquals("ACCEPTED", orderStatus(orderId));
        assertEquals(2, jdbc.queryForObject("SELECT COUNT(*) FROM payment_events", Integer.class));

        // A second distinct payment.succeeded for the same order does not create a second payment event effect.
        String secondEventId = "evt-second-" + UUID.randomUUID();
        HttpResult second = sendSignedWebhook(json(succeededEvent(secondEventId, orderId)),
                Instant.now().getEpochSecond(), WEBHOOK_SECRET);
        assertEquals(200, second.status(), second.body());
        assertEquals(200, second.status());
        // Both distinct event ids are recorded once each.
        assertEquals(3, jdbc.queryForObject("SELECT COUNT(*) FROM payment_events", Integer.class));
        assertEquals(1, jdbc.queryForObject(
                "SELECT COUNT(*) FROM payment_events WHERE event_id = ?", Integer.class, secondEventId));
    }

    @Test
    void paymentSucceededRequiresOrderIdAndSupportsNestedProviderEnvelope() {
        Session customer = demoCustomer();
        Session restaurant = demoRestaurant();
        UUID orderId = UUID.fromString(createPlacedOrder(customer, restaurant.id(), "pay-nested-" + UUID.randomUUID()));

        // Missing order reference -> 400, nothing recorded.
        Map<String, Object> missingOrder = new LinkedHashMap<>();
        missingOrder.put("event_id", "evt-missing-order-" + UUID.randomUUID());
        missingOrder.put("type", "payment.succeeded");
        HttpResult invalid = sendSignedWebhook(json(missingOrder), Instant.now().getEpochSecond(), WEBHOOK_SECRET);
        assertEquals(400, invalid.status(), invalid.body());
        assertEquals("INVALID_WEBHOOK_PAYLOAD", invalid.errorCode());
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM payment_events", Integer.class));

        // Typical provider envelope: data.object.metadata.order_id + data.object.payment_reference.
        String eventId = "evt-nested-" + UUID.randomUUID();
        Map<String, Object> providerEnvelope = Map.of(
                "id", eventId,
                "type", "payment.succeeded",
                "data", Map.of(
                        "object", Map.of(
                                "payment_reference", "pay_nested_123",
                                "metadata", Map.of("order_id", orderId.toString()))));
        HttpResult processed = sendSignedWebhook(json(providerEnvelope),
                Instant.now().getEpochSecond(), WEBHOOK_SECRET);
        assertEquals(200, processed.status(), processed.body());
        assertEquals("PROCESSED", processed.json().get("result").asText());
        assertEquals(orderId.toString(), processed.json().get("order_id").asText());
        assertEquals("SUCCEEDED", paymentStatus(orderId));
        assertEquals("pay_nested_123", jdbc.queryForObject(
                "SELECT payment_reference FROM orders WHERE id = ?", String.class, orderId));
    }

    private String paymentStatus(UUID orderId) {
        return jdbc.queryForObject("SELECT payment_status::text FROM orders WHERE id = ?", String.class, orderId);
    }

    private String orderStatus(UUID orderId) {
        return jdbc.queryForObject("SELECT status::text FROM orders WHERE id = ?", String.class, orderId);
    }
}
