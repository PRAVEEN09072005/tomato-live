package com.tomatolive.support;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.tomatolive.auth.DataSeeder;
import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import redis.embedded.RedisServer;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.io.IOException;
import java.math.BigDecimal;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

/**
 * Shared integration-test harness.
 *
 * <p>Starts a real PostgreSQL engine (Flyway applies {@code V1__init_schema.sql}) and a real
 * Redis server on ephemeral ports, then boots the complete Spring Boot application with random
 * port. No Docker is needed. Every test gets a clean database and Redis keyspace.</p>
 *
 * <p>Background schedulers use very long intervals so tests are deterministic: dispatch tests
 * invoke {@code DispatchWorker.drainQueue()} explicitly after READY to prove the HTTP handler
 * itself never dispatches synchronously.</p>
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
public abstract class IntegrationTestBase {

    protected static final String DEMO_PASSWORD = DataSeeder.DEMO_PASSWORD;
    protected static final String CUSTOMER_EMAIL = "customer@tomatolive.test";
    protected static final String RESTAURANT_EMAIL = "restaurant@tomatolive.test";
    protected static final String RIDER_EMAIL = "rider@tomatolive.test";
    protected static final String ADMIN_EMAIL = "admin@tomatolive.test";
    protected static final String WEBHOOK_SECRET = "whsec_aiopen_r2_test";

    protected static final double RESTAURANT_LAT = 12.9716;
    protected static final double RESTAURANT_LNG = 77.5946;
    protected static final double DELIVERY_LAT = 12.9750;
    protected static final double DELIVERY_LNG = 77.5980;

    private static final EmbeddedPostgres POSTGRES;
    private static final RedisServer REDIS;
    private static final int REDIS_PORT;
    private static final HttpClient CLIENT = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(5))
            .followRedirects(HttpClient.Redirect.NORMAL)
            .build();

    static {
        try {
            POSTGRES = EmbeddedPostgres.builder().setPort(0).start();
            REDIS_PORT = freePort();
            REDIS = new RedisServer(REDIS_PORT);
            REDIS.start();
            Runtime.getRuntime().addShutdownHook(new Thread(() -> {
                try {
                    REDIS.stop();
                } catch (Exception ignored) {
                    // Best effort during JVM shutdown.
                }
                try {
                    POSTGRES.close();
                } catch (Exception ignored) {
                    // Best effort during JVM shutdown.
                }
            }, "embedded-services-shutdown"));
        } catch (Exception ex) {
            throw new ExceptionInInitializerError("Could not start embedded PostgreSQL/Redis: " + ex);
        }
    }

    @LocalServerPort
    protected int port;

    @Autowired
    protected JdbcTemplate jdbc;

    @Autowired
    protected StringRedisTemplate redis;

    @Autowired
    protected ObjectMapper objectMapper;

    @DynamicPropertySource
    static void registerProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", () -> POSTGRES.getJdbcUrl("postgres", "postgres"));
        registry.add("spring.datasource.username", () -> "postgres");
        registry.add("spring.datasource.password", () -> "postgres");
        registry.add("spring.data.redis.host", () -> "127.0.0.1");
        registry.add("spring.data.redis.port", () -> REDIS_PORT);
        registry.add("spring.data.redis.password", () -> "");

        // Demo users are needed by most tests; eval hook is exercised explicitly.
        registry.add("tomato.demo-data.enabled", () -> "true");
        registry.add("tomato.eval.enabled", () -> "true");

        // Long scheduler intervals keep tests deterministic; worker is called explicitly.
        registry.add("tomato.dispatch.poll-interval-ms", () -> "3600000");
        registry.add("tomato.dispatch.expiry-interval-ms", () -> "3600000");
        registry.add("tomato.dispatch.retry-scan-interval-ms", () -> "3600000");
        registry.add("tomato.tracking.heartbeat-interval-ms", () -> "3600000");

        registry.add("logging.level.root", () -> "WARN");
        registry.add("logging.level.com.tomatolive", () -> "WARN");
    }

    @BeforeEach
    void resetState() {
        // Children of orders cascade on delete (order_events, dispatch_offers).
        jdbc.execute("DELETE FROM payment_events");
        jdbc.execute("DELETE FROM orders");
        jdbc.update("""
                DELETE FROM users
                 WHERE email NOT IN ('customer@tomatolive.test', 'restaurant@tomatolive.test',
                                     'rider@tomatolive.test', 'admin@tomatolive.test')
                """);
        jdbc.update("""
                UPDATE riders
                   SET capacity = 3, active_orders = 0, current_lat = NULL, current_lng = NULL,
                       last_location_at = NULL, is_active = TRUE, vehicle_type = 'BIKE'
                 WHERE user_id = (SELECT id FROM users WHERE email = 'rider@tomatolive.test')
                """);
        jdbc.update("""
                UPDATE restaurant_profiles
                   SET name = 'Tomato Live Kitchen', address = '12 Tomato Lane, Bengaluru',
                       lat = ?, lng = ?, prep_time_seconds = 300, is_open = TRUE
                 WHERE user_id = (SELECT id FROM users WHERE email = 'restaurant@tomatolive.test')
                """, RESTAURANT_LAT, RESTAURANT_LNG);
        redis.execute((RedisCallback<Void>) connection -> {
            connection.serverCommands().flushDb();
            return null;
        });
    }

    private static int freePort() throws IOException {
        try (ServerSocket socket = new ServerSocket(0)) {
            socket.setReuseAddress(true);
            return socket.getLocalPort();
        }
    }

    // ---------------------------------------------------------------------
    // HTTP helpers
    // ---------------------------------------------------------------------

    protected String baseUrl() {
        return "http://localhost:" + port;
    }

    protected HttpResult get(String path, String token) {
        return exchange("GET", path, token, null, null);
    }

    protected HttpResult post(String path, String token, Object body, String... headers) {
        try {
            byte[] bytes = body == null ? new byte[0] : objectMapper.writeValueAsBytes(body);
            return exchange("POST", path, token, bytes, "application/json", headers);
        } catch (IOException ex) {
            throw new IllegalStateException("Could not serialize test request body", ex);
        }
    }

    /** Sends a raw body without Authorization; callers supply Content-Type / signature headers. */
    protected HttpResult postRaw(String path, byte[] rawBody, String... headers) {
        return exchange("POST", path, null, rawBody, null, headers);
    }

    private HttpResult exchange(String method, String path, String token, byte[] body,
                                String contentType, String... headers) {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(baseUrl() + path))
                .timeout(Duration.ofSeconds(30));
        if ("GET".equals(method)) {
            builder.GET();
        } else {
            builder.POST(body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofByteArray(body));
        }
        if (token != null && !token.isBlank()) {
            builder.header("Authorization", "Bearer " + token);
        }
        if (contentType != null) {
            builder.header("Content-Type", contentType);
        }
        for (int i = 0; i + 1 < headers.length; i += 2) {
            builder.header(headers[i], headers[i + 1]);
        }
        try {
            HttpResponse<byte[]> response = CLIENT.send(builder.build(), HttpResponse.BodyHandlers.ofByteArray());
            String text = new String(response.body(), StandardCharsets.UTF_8);
            JsonNode json = null;
            if (!text.isBlank()) {
                try {
                    json = objectMapper.readTree(text);
                } catch (IOException ignored) {
                    // Non-JSON response (HTML docs, plain text, etc.).
                }
            }
            return new HttpResult(response.statusCode(), response.headers(), text, json);
        } catch (IOException ex) {
            throw new IllegalStateException("HTTP " + method + " " + path + " failed", ex);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("HTTP " + method + " " + path + " interrupted", ex);
        }
    }

    // ---------------------------------------------------------------------
    // Auth / actor helpers
    // ---------------------------------------------------------------------

    protected record Session(UUID id, String email, String role, String token) {
    }

    protected Session login(String email, String password) {
        HttpResult result = post("/api/auth/login", null, Map.of("email", email, "password", password));
        assertEquals(200, result.status(), () -> "login failed: " + result.body());
        return sessionFrom(result.json());
    }

    protected Session demoCustomer() {
        return login(CUSTOMER_EMAIL, DEMO_PASSWORD);
    }

    protected Session demoRestaurant() {
        return login(RESTAURANT_EMAIL, DEMO_PASSWORD);
    }

    protected Session demoRider() {
        return login(RIDER_EMAIL, DEMO_PASSWORD);
    }

    protected Session demoAdmin() {
        return login(ADMIN_EMAIL, DEMO_PASSWORD);
    }

    protected Session registerRider(String email, int capacity) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("role", "rider");
        body.put("email", email);
        body.put("password", DEMO_PASSWORD);
        body.put("full_name", "Rider " + email);
        body.put("capacity", capacity);
        body.put("vehicle_type", "BIKE");
        HttpResult result = post("/api/auth/register", null, body);
        assertEquals(201, result.status(), () -> "rider registration failed: " + result.body());
        return sessionFrom(result.json());
    }

    private Session sessionFrom(JsonNode actor) {
        assertNotNull(actor, "actor JSON is required");
        assertNotNull(actor.get("token"), "actor must include token");
        return new Session(
                UUID.fromString(actor.get("id").asText()),
                actor.path("email").asText(null),
                actor.path("role").asText(null),
                actor.get("token").asText());
    }

    // ---------------------------------------------------------------------
    // Order / payment / rider helpers
    // ---------------------------------------------------------------------

    protected Map<String, Object> orderBody(UUID restaurantId) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("restaurant_id", restaurantId.toString());
        body.put("delivery_address", "42 Test Avenue, Bengaluru");
        body.put("delivery_lat", DELIVERY_LAT);
        body.put("delivery_lng", DELIVERY_LNG);
        body.put("items", List.of(Map.of(
                "name", "Margherita Pizza",
                "quantity", 2,
                "unit_price", new BigDecimal("12.50"))));
        body.put("notes", "Integration test order");
        return body;
    }

    protected HttpResult createOrder(Session customer, UUID restaurantId, String idempotencyKey) {
        return post("/api/orders", customer.token(), orderBody(restaurantId), "Idempotency-Key", idempotencyKey);
    }

    protected String createPlacedOrder(Session customer, UUID restaurantId, String idempotencyKey) {
        HttpResult result = createOrder(customer, restaurantId, idempotencyKey);
        assertEquals(201, result.status(), () -> "order creation failed: " + result.body());
        return result.json().get("id").asText();
    }

    protected HttpResult changeStatus(Session actor, String orderId, String status) {
        return post("/api/orders/" + orderId + "/status", actor.token(), Map.of("status", status));
    }

    protected HttpResult pingRider(Session rider, double lat, double lng) {
        return post("/api/riders/" + rider.id() + "/location", rider.token(), Map.of("lat", lat, "lng", lng));
    }

    protected void pingRiderOk(Session rider, double lat, double lng) {
        HttpResult result = pingRider(rider, lat, lng);
        assertEquals(200, result.status(), () -> "rider ping failed: " + result.body());
        assertEquals(true, result.json().path("online").asBoolean(),
                () -> "rider must be stored in Redis online state: " + result.body());
    }

    protected static String hmacSignature(byte[] rawBody, long timestamp, String secret) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            mac.update((timestamp + ".").getBytes(StandardCharsets.US_ASCII));
            mac.update(rawBody);
            return "t=" + timestamp + ",v1=" + HexFormat.of().formatHex(mac.doFinal());
        } catch (GeneralSecurityException ex) {
            throw new IllegalStateException("HMAC unavailable", ex);
        }
    }

    protected byte[] paymentSucceededBody(String eventId, String orderId) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("event_id", eventId);
        payload.put("type", "payment.succeeded");
        payload.put("order_id", orderId);
        payload.put("payment_reference", "pay_" + UUID.randomUUID());
        payload.put("amount", 2500);
        try {
            return objectMapper.writeValueAsBytes(payload);
        } catch (IOException ex) {
            throw new IllegalStateException(ex);
        }
    }

    protected HttpResult sendSignedWebhook(byte[] body, long timestamp, String secret) {
        return postRaw("/api/payments/webhook", body,
                "Content-Type", "application/json",
                "X-Signature", hmacSignature(body, timestamp, secret));
    }

    /** Delivers a fresh, validly signed payment.succeeded event and returns the HTTP result. */
    protected HttpResult payOrder(String orderId) {
        byte[] body = paymentSucceededBody("evt-" + UUID.randomUUID(), orderId);
        HttpResult result = sendSignedWebhook(body, Instant.now().getEpochSecond(), WEBHOOK_SECRET);
        assertEquals(200, result.status(), () -> "payment webhook failed: " + result.body());
        assertEquals("PROCESSED", result.json().path("result").asText(), () -> "webhook result: " + result.body());
        return result;
    }

    /** Creates, pays, accepts and marks READY. Dispatch is enqueued asynchronously after commit. */
    protected String createReadyOrder(Session customer, Session restaurant, String idempotencyKey) {
        String orderId = createPlacedOrder(customer, restaurant.id(), idempotencyKey);
        payOrder(orderId);
        HttpResult accepted = changeStatus(restaurant, orderId, "ACCEPTED");
        assertEquals(200, accepted.status(), () -> "ACCEPTED failed: " + accepted.body());
        HttpResult ready = changeStatus(restaurant, orderId, "READY");
        assertEquals(200, ready.status(), () -> "READY failed: " + ready.body());
        return orderId;
    }

    protected JsonNode firstOfferFor(Session rider, String expectedOrderId) {
        HttpResult result = get("/api/riders/" + rider.id() + "/offers", rider.token());
        assertEquals(200, result.status(), () -> "offer inbox failed: " + result.body());
        JsonNode offers = result.json().path("offers");
        for (JsonNode offer : offers) {
            if (expectedOrderId.equals(offer.path("order_id").asText())) {
                return offer;
            }
        }
        return null;
    }

    protected String errorCode(HttpResult result) {
        return result.json() == null ? null : result.json().path("error").path("code").asText(null);
    }

    protected record HttpResult(int status, HttpHeaders headers, String body, JsonNode json) {

        public String header(String name) {
            return headers.firstValue(name).orElse(null);
        }

        public String errorCode() {
            return json == null ? null : json.path("error").path("code").asText(null);
        }
    }
}
