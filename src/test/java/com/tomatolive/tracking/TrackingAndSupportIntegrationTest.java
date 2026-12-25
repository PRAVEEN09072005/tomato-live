package com.tomatolive.tracking;

import com.fasterxml.jackson.databind.JsonNode;
import com.tomatolive.common.Haversine;
import com.tomatolive.dispatch.DispatchWorker;
import com.tomatolive.support.IntegrationTestBase;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * M5 (SSE tracking + dynamic Haversine ETA) and M7 (DB/location-grounded support answers).
 */
class TrackingAndSupportIntegrationTest extends IntegrationTestBase {

    @Autowired
    private DispatchWorker dispatchWorker;

    // ---------------------------------------------------------------------
    // M5 — SSE tracking
    // ---------------------------------------------------------------------

    @Test
    void trackStreamsSnapshotsStatusUpdatesRiderLocationsAndDynamicEta() throws Exception {
        Session customer = demoCustomer();
        Session restaurant = demoRestaurant();
        Session rider = demoRider();
        pingRiderOk(rider, RESTAURANT_LAT + 0.002, RESTAURANT_LNG + 0.002);

        String orderId = createPlacedOrder(customer, restaurant.id(), "sse-" + UUID.randomUUID());

        // Without credentials the stream is rejected with the JSON envelope.
        HttpResult unauthorized = get("/api/orders/" + orderId + "/track", null);
        assertEquals(401, unauthorized.status(), unauthorized.body());
        assertEquals("UNAUTHORIZED", unauthorized.errorCode());

        SseCollector sse = new SseCollector(orderId, customer.token());
        try {
            // Initial snapshot frame.
            JsonNode snapshot = sse.awaitType("snapshot", 10_000);
            assertNotNull(snapshot, "expected an initial snapshot SSE frame");
            assertEquals(orderId, snapshot.get("order_id").asText());
            assertEquals("PLACED", snapshot.get("status").asText());
            assertEquals("PENDING", snapshot.get("payment_status").asText());
            assertEquals(orderId, snapshot.get("order").get("id").asText());
            assertEquals(0, snapshot.get("order").get("total").decimalValue().compareTo(new java.math.BigDecimal("25.00")));
            assertFalse(snapshot.get("eta").get("available").asBoolean(),
                    "no assigned rider yet, so ETA must be reported unavailable rather than invented");

            // Payment update is broadcast as an order_status frame.
            payOrder(orderId);
            JsonNode paidFrame = awaitOrderStatus(sse, "PLACED", 10_000);
            assertNotNull(paidFrame, "expected order_status frame after payment");
            assertEquals("SUCCEEDED", paidFrame.get("payment_status").asText());

            assertEquals(200, changeStatus(restaurant, orderId, "ACCEPTED").status());
            JsonNode acceptedFrame = awaitOrderStatus(sse, "ACCEPTED", 10_000);
            assertNotNull(acceptedFrame, "expected ACCEPTED status frame");

            assertEquals(200, changeStatus(restaurant, orderId, "READY").status());
            JsonNode readyFrame = awaitOrderStatus(sse, "READY", 10_000);
            assertNotNull(readyFrame, "expected READY status frame");
            assertTrue(readyFrame.get("rider_id") == null || readyFrame.get("rider_id").isNull());

            // Dispatch asynchronously and accept the offer as the rider.
            dispatchWorker.drainQueue();
            JsonNode offer = firstOfferFor(rider, orderId);
            assertNotNull(offer, "expected a dispatch offer for the online rider");
            String offerId = offer.get("offer_id").asText();
            HttpResult accepted = post("/api/riders/" + rider.id() + "/offers/" + offerId + "/accept",
                    rider.token(), null);
            assertEquals(200, accepted.status(), accepted.body());

            // Assigned snapshot/status frame must carry the rider id.
            JsonNode assignedFrame = awaitOrderStatusWithRider(sse, "READY", rider.id(), 10_000);
            assertNotNull(assignedFrame, "expected READY order_status frame with rider_id after accept");

            // Rider pings from a known offset; the server computes Haversine distance + ETA.
            double pingLat = 12.9800;
            double pingLng = 77.6050;
            pingRiderOk(rider, pingLat, pingLng);

            JsonNode locationFrame = sse.awaitType("rider_location", 10_000);
            assertNotNull(locationFrame, "expected rider_location SSE frame after ping");
            assertEquals(orderId, locationFrame.get("order_id").asText());
            assertEquals(rider.id().toString(), locationFrame.get("rider_id").asText());
            assertEquals("READY", locationFrame.get("status").asText());
            assertEquals(pingLat, locationFrame.get("lat").asDouble(), 1e-9);
            assertEquals(pingLng, locationFrame.get("lng").asDouble(), 1e-9);

            double expectedDistance = Haversine.round2(
                    Haversine.distanceKm(pingLat, pingLng, DELIVERY_LAT, DELIVERY_LNG));
            long expectedEtaSeconds = Haversine.travelSeconds(
                    Haversine.distanceKm(pingLat, pingLng, DELIVERY_LAT, DELIVERY_LNG), 20.0);
            assertEquals(expectedDistance, locationFrame.get("distance_km").asDouble(), 0.011);
            assertEquals(expectedEtaSeconds, locationFrame.get("eta_seconds").asLong());
            assertTrue(locationFrame.get("eta_seconds").asLong() > 0);
            assertTrue(locationFrame.get("eta_minutes").asLong() >= 1);
            JsonNode locationEta = locationFrame.get("eta");
            assertTrue(locationEta.get("available").asBoolean());
            assertEquals("haversine_rider_to_dropoff", locationEta.get("source").asText());

            // Rider picks up the order; the status frame reflects PICKED_UP.
            assertEquals(200, changeStatus(rider, orderId, "PICKED_UP").status());
            JsonNode pickedUpFrame = awaitOrderStatus(sse, "PICKED_UP", 10_000);
            assertNotNull(pickedUpFrame, "expected PICKED_UP status frame");

            // A second ping while in transit recomputes ETA dynamically from the new position.
            double secondLat = 12.9760;
            double secondLng = 77.5990;
            pingRiderOk(rider, secondLat, secondLng);
            JsonNode secondLocation;
            do {
                secondLocation = sse.awaitType("rider_location", 10_000);
                assertNotNull(secondLocation, "expected second rider_location frame");
            } while (!"PICKED_UP".equals(secondLocation.get("status").asText()));
            long secondEta = secondLocation.get("eta_seconds").asLong();
            long firstEta = locationFrame.get("eta_seconds").asLong();
            assertTrue(secondEta < firstEta, "moving closer must lower the Haversine ETA");

            // Delivered is terminal: ETA becomes zero and capacity is released.
            assertEquals(200, changeStatus(rider, orderId, "DELIVERED").status());
            JsonNode deliveredFrame = awaitOrderStatus(sse, "DELIVERED", 10_000);
            assertNotNull(deliveredFrame, "expected DELIVERED status frame");
            assertEquals("DELIVERED", deliveredFrame.get("order").get("status").asText());
            assertTrue(deliveredFrame.get("eta").get("available").asBoolean());
            assertEquals("delivered", deliveredFrame.get("eta").get("source").asText());
            assertEquals(0L, deliveredFrame.get("eta").get("eta_seconds").asLong());
            assertEquals(0, jdbc.queryForObject(
                    "SELECT active_orders FROM riders WHERE user_id = ?", Integer.class, rider.id()));
        } finally {
            sse.close();
        }
    }

    // ---------------------------------------------------------------------
    // M7 — grounded support
    // ---------------------------------------------------------------------

    @Test
    void supportReportsPaymentPendingFromOrderLookupFactsOnly() {
        Session customer = demoCustomer();
        Session restaurant = demoRestaurant();
        String orderId = createPlacedOrder(customer, restaurant.id(), "support-pay-" + UUID.randomUUID());

        // order id embedded in the question.
        HttpResult result = post("/api/support/ask", customer.token(),
                Map.of("question", "Why is my order " + orderId + " delayed?"));
        assertEquals(200, result.status(), result.body());
        JsonNode body = result.json();
        assertEquals("PAYMENT_PENDING", body.get("delay_reason").asText());
        assertEquals(orderId, body.get("order_id").asText());
        assertEquals("PLACED", body.get("status").asText());
        assertEquals("PENDING", body.get("payment_status").asText());
        assertEquals(1, body.get("delay_minutes").asLong());
        assertTrue(body.get("answer").asText().contains(orderId));
        assertTrue(body.get("answer").asText().contains("PAYMENT_PENDING"));
        assertTrue(body.get("tools_used").toString().contains("order_lookup"));

        JsonNode facts = body.get("facts");
        assertEquals(orderId, facts.get("order_id").asText());
        assertEquals("PLACED", facts.get("status").asText());
        assertEquals("PENDING", facts.get("payment_status").asText());
        assertEquals(0, facts.get("total").decimalValue().compareTo(new java.math.BigDecimal("25.00")));
        assertEquals("Tomato Live Kitchen", facts.get("restaurant").get("name").asText());

        // Explicit order_id field is equivalent.
        HttpResult explicit = post("/api/support/ask", customer.token(),
                Map.of("question", "What is happening?", "order_id", orderId));
        assertEquals(200, explicit.status(), explicit.body());
        assertEquals("PAYMENT_PENDING", explicit.json().get("delay_reason").asText());

        // Without an order reference the tool refuses to guess.
        HttpResult missing = post("/api/support/ask", customer.token(),
                Map.of("question", "Why is my food late?"));
        assertEquals(400, missing.status(), missing.body());
        assertEquals("ORDER_ID_REQUIRED", missing.errorCode());

        // A user who cannot view the order cannot query support facts about it.
        Session rider = demoRider();
        HttpResult forbidden = post("/api/support/ask", rider.token(),
                Map.of("question", "Any update?", "order_id", orderId));
        assertEquals(403, forbidden.status(), forbidden.body());
        assertEquals("FORBIDDEN", forbidden.errorCode());
    }

    @Test
    void supportReportsKitchenPrepDelayBeyondConfiguredThreshold() {
        Session customer = demoCustomer();
        Session restaurant = demoRestaurant();
        String orderId = createPlacedOrder(customer, restaurant.id(), "support-kitchen-" + UUID.randomUUID());
        payOrder(orderId);
        assertEquals(200, changeStatus(restaurant, orderId, "ACCEPTED").status());

        // Simulate the kitchen having prepared for 10 minutes (> 300s threshold).
        jdbc.update("UPDATE orders SET accepted_at = now() - interval '600 seconds' WHERE id = ?",
                UUID.fromString(orderId));

        HttpResult result = post("/api/support/ask", customer.token(),
                Map.of("question", "My order " + orderId + " is taking long, why?"));
        assertEquals(200, result.status(), result.body());
        JsonNode body = result.json();
        assertEquals("KITCHEN_PREP_DELAY", body.get("delay_reason").asText());
        assertEquals("ACCEPTED", body.get("status").asText());
        assertTrue(body.get("delay_minutes").asLong() >= 5);
        long elapsed = body.get("facts").get("kitchen_elapsed_seconds").asLong();
        assertTrue(elapsed >= 595 && elapsed <= 620, "kitchen elapsed should reflect the DB timestamp: " + elapsed);
        assertTrue(body.get("facts").get("thresholds").get("kitchen_prep_delay_seconds").asLong() == 300);
        assertTrue(body.get("answer").asText().contains("KITCHEN_PREP_DELAY"));
        assertTrue(body.get("answer").asText().contains("300s"));
    }

    @Test
    void supportReportsNoRiderAvailableFromRedisPresence() {
        Session customer = demoCustomer();
        Session restaurant = demoRestaurant();
        String orderId = createReadyOrder(customer, restaurant, "support-norider-" + UUID.randomUUID());

        HttpResult result = post("/api/support/ask", customer.token(),
                Map.of("question", "Will my order " + orderId + " arrive soon?"));
        assertEquals(200, result.status(), result.body());
        JsonNode body = result.json();
        assertEquals("NO_RIDER_AVAILABLE", body.get("delay_reason").asText());
        assertEquals("READY", body.get("status").asText());
        JsonNode riders = body.get("facts").get("riders");
        assertEquals(0, riders.get("online_within_radius").asInt());
        assertEquals(0, riders.get("eligible_within_radius").asInt());
        assertEquals(0, riders.get("eligible_rider_ids").size());
        assertEquals(0, body.get("facts").get("offers").get("total").asInt());
        assertTrue(body.get("delay_minutes").asLong() >= 1);
        assertTrue(body.get("answer").asText().contains("NO_RIDER_AVAILABLE"));
    }

    @Test
    void supportReportsDispatchTimeoutWhenRiderIsEligibleButNoOfferExists() {
        Session customer = demoCustomer();
        Session restaurant = demoRestaurant();
        Session rider = demoRider();
        pingRiderOk(rider, RESTAURANT_LAT + 0.001, RESTAURANT_LNG + 0.001);

        String orderId = createReadyOrder(customer, restaurant, "support-timeout-" + UUID.randomUUID());
        // Worker has not run, so the READY order sits in the queue with no offer. Backdate READY
        // beyond the 45s support dispatch threshold.
        jdbc.update("UPDATE orders SET ready_at = now() - interval '120 seconds' WHERE id = ?",
                UUID.fromString(orderId));

        HttpResult result = post("/api/support/ask", customer.token(),
                Map.of("question", "Why is nobody picking up order " + orderId + "?"));
        assertEquals(200, result.status(), result.body());
        JsonNode body = result.json();
        assertEquals("DISPATCH_TIMEOUT", body.get("delay_reason").asText());
        JsonNode facts = body.get("facts");
        assertEquals(0, facts.get("offers").get("expired").asInt());
        assertFalse(facts.get("offers").get("pending_active").asBoolean());
        assertEquals(1, facts.get("riders").get("eligible_within_radius").asInt());
        assertTrue(facts.get("ready_age_seconds").asLong() >= 115);
        assertEquals(45, facts.get("thresholds").get("dispatch_timeout_seconds").asLong());
        assertTrue(body.get("delay_minutes").asLong() >= 1);
        assertTrue(body.get("answer").asText().contains("DISPATCH_TIMEOUT"));
    }

    @Test
    void supportReportsTrafficDelayForLateTransitAndNoneAfterDelivery() {
        Session customer = demoCustomer();
        Session restaurant = demoRestaurant();
        Session rider = demoRider();
        pingRiderOk(rider, RESTAURANT_LAT + 0.001, RESTAURANT_LNG + 0.001);

        String orderId = createReadyOrder(customer, restaurant, "support-traffic-" + UUID.randomUUID());
        dispatchWorker.drainQueue();
        JsonNode offer = firstOfferFor(rider, orderId);
        assertNotNull(offer);
        assertEquals(200, post("/api/riders/" + rider.id() + "/offers/" + offer.get("offer_id").asText()
                + "/accept", rider.token(), null).status());
        assertEquals(200, changeStatus(rider, orderId, "PICKED_UP").status());

        // Simulate two hours in transit; the Haversine baseline + grace is far lower.
        jdbc.update("UPDATE orders SET picked_up_at = now() - interval '2 hours' WHERE id = ?",
                UUID.fromString(orderId));

        HttpResult result = post("/api/support/ask", customer.token(),
                Map.of("question", "Where is my order " + orderId + "? It has been hours."));
        assertEquals(200, result.status(), result.body());
        JsonNode body = result.json();
        assertEquals("TRAFFIC_OR_TRANSIT_DELAY", body.get("delay_reason").asText());
        assertEquals("PICKED_UP", body.get("status").asText());
        JsonNode facts = body.get("facts");
        assertTrue(facts.get("picked_up_age_seconds").asLong() >= 7195);
        assertEquals(rider.id().toString(), facts.get("riders").get("assigned_rider_id").asText());
        assertTrue(facts.get("riders").get("assigned_rider_online").asBoolean());
        assertTrue(facts.get("riders").has("assigned_rider_lat"));
        assertTrue(facts.get("eta").get("rider_location_available").asBoolean());
        assertTrue(body.get("delay_minutes").asLong() >= 100);
        assertTrue(body.get("answer").asText().contains("TRAFFIC_OR_TRANSIT_DELAY"));

        // Delivered orders are terminal and report no delay.
        assertEquals(200, changeStatus(rider, orderId, "DELIVERED").status());
        HttpResult done = post("/api/support/ask", customer.token(),
                Map.of("question", "Is order " + orderId + " still delayed?"));
        assertEquals(200, done.status(), done.body());
        JsonNode doneBody = done.json();
        assertEquals("DELIVERED", doneBody.get("status").asText());
        assertEquals("NONE", doneBody.get("delay_reason").asText());
        assertEquals(0L, doneBody.get("eta_seconds").asLong());
        assertEquals(0L, doneBody.get("delay_minutes").asLong());
        assertTrue(doneBody.get("answer").asText().contains("NONE"));
    }

    // ---------------------------------------------------------------------
    // SSE test utilities
    // ---------------------------------------------------------------------

    private static JsonNode awaitOrderStatus(SseCollector sse, String status, long timeoutMs) {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
        while (System.nanoTime() < deadline) {
            JsonNode event = sse.poll(remainingMs(deadline));
            if (event == null) {
                return null;
            }
            if ("order_status".equals(event.path("type").asText())
                    && status.equals(event.path("status").asText())) {
                return event;
            }
        }
        return null;
    }

    private static JsonNode awaitOrderStatusWithRider(SseCollector sse, String status, UUID riderId, long timeoutMs) {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
        while (System.nanoTime() < deadline) {
            JsonNode event = sse.poll(remainingMs(deadline));
            if (event == null) {
                return null;
            }
            if ("order_status".equals(event.path("type").asText())
                    && status.equals(event.path("status").asText())
                    && riderId.toString().equals(event.path("rider_id").asText())) {
                return event;
            }
        }
        return null;
    }

    private static long remainingMs(long deadlineNanos) {
        return Math.max(1L, TimeUnit.NANOSECONDS.toMillis(deadlineNanos - System.nanoTime()));
    }

    /** Minimal SSE client: consumes unnamed {@code data:} frames into a queue. */
    private final class SseCollector implements AutoCloseable {

        private final BlockingQueue<JsonNode> events = new LinkedBlockingQueue<>();
        private final HttpResponse<InputStream> response;
        private final Thread reader;

        SseCollector(String orderId, String token) throws Exception {
            HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
            HttpRequest request = HttpRequest.newBuilder(
                            URI.create(baseUrl() + "/api/orders/" + orderId + "/track?token=" + token))
                    .header("Accept", "text/event-stream")
                    .timeout(Duration.ofSeconds(10))
                    .GET()
                    .build();
            this.response = client.send(request, HttpResponse.BodyHandlers.ofInputStream());
            assertEquals(200, response.statusCode(), "SSE handshake must succeed");
            String contentType = response.headers().firstValue("Content-Type").orElse("");
            assertTrue(contentType.startsWith("text/event-stream"),
                    () -> "expected text/event-stream but got " + contentType);
            this.reader = new Thread(this::readLoop, "sse-test-reader");
            this.reader.setDaemon(true);
            this.reader.start();
        }

        private void readLoop() {
            try (BufferedReader bufferedReader = new BufferedReader(
                    new InputStreamReader(response.body(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = bufferedReader.readLine()) != null) {
                    if (!line.startsWith("data:")) {
                        continue;
                    }
                    String data = line.substring("data:".length()).trim();
                    if (data.isEmpty()) {
                        continue;
                    }
                    try {
                        events.offer(objectMapper.readTree(data));
                    } catch (IOException ignored) {
                        // Ignore malformed frames; tests assert on valid JSON frames.
                    }
                }
            } catch (IOException ignored) {
                // Stream closed by the test (or server shutdown).
            }
        }

        JsonNode poll(long timeoutMs) {
            try {
                return events.poll(timeoutMs, TimeUnit.MILLISECONDS);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                return null;
            }
        }

        JsonNode awaitType(String type, long timeoutMs) {
            long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
            while (System.nanoTime() < deadline) {
                JsonNode event = poll(remainingMs(deadline));
                if (event == null) {
                    return null;
                }
                if (type.equals(event.path("type").asText())) {
                    return event;
                }
            }
            return null;
        }

        @Override
        public void close() {
            try {
                response.body().close();
            } catch (IOException ignored) {
                // Best effort.
            }
            reader.interrupt();
        }
    }
}
