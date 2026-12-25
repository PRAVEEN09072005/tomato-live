package com.tomatolive.payment;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.tomatolive.common.AfterCommit;
import com.tomatolive.common.ApiException;
import com.tomatolive.common.DbTime;
import com.tomatolive.common.ErrorCode;
import com.tomatolive.config.TomatoProperties;
import com.tomatolive.orders.OrderRepository;
import com.tomatolive.orders.OrderRow;
import com.tomatolive.tracking.TrackingService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * M6 — signed payment webhook ingestion.
 *
 * <p>Verification order: timestamp skew (±300s by default) → HMAC-SHA256 over
 * {@code "<t>.<raw body>"} → constant-time comparison ({@link MessageDigest#isEqual}) →
 * JSON parsing → transactional event deduplication by {@code event_id} → order update.</p>
 *
 * <p>Only a verified {@code payment.succeeded} event moves {@code orders.payment_status} to
 * {@code SUCCEEDED}; the order state machine independently refuses PLACED → ACCEPTED until that
 * flag is set. Replaying an already-recorded {@code event_id} is acknowledged with 200 but never
 * re-applied.</p>
 */
@Service
public class PaymentWebhookService {

    private static final Logger log = LoggerFactory.getLogger(PaymentWebhookService.class);
    private static final String HMAC_ALGORITHM = "HmacSHA256";

    private final JdbcTemplate jdbc;
    private final OrderRepository orders;
    private final TrackingService trackingService;
    private final ObjectMapper objectMapper;
    private final byte[] webhookSecret;
    private final long toleranceSeconds;

    public PaymentWebhookService(JdbcTemplate jdbc, OrderRepository orders, TrackingService trackingService,
                                 ObjectMapper objectMapper, TomatoProperties properties) {
        this.jdbc = jdbc;
        this.orders = orders;
        this.trackingService = trackingService;
        this.objectMapper = objectMapper;
        String secret = properties.getPayment().getWebhookSecret();
        if (secret == null || secret.isBlank()) {
            throw new IllegalStateException("PAYMENT_WEBHOOK_SECRET (tomato.payment.webhook-secret) must not be blank");
        }
        if (properties.getPayment().getToleranceSeconds() <= 0) {
            throw new IllegalStateException("tomato.payment.tolerance-seconds must be positive");
        }
        this.webhookSecret = secret.getBytes(StandardCharsets.UTF_8);
        this.toleranceSeconds = properties.getPayment().getToleranceSeconds();
    }

    /**
     * Verifies and processes one delivery. The HTTP status is always 200 for an authentic event,
     * including duplicates and unrelated event types; invalid signatures never reach the database.
     */
    @Transactional
    public WebhookResponse handle(String signatureHeader, byte[] rawBody) {
        byte[] body = rawBody == null ? new byte[0] : rawBody;
        ParsedSignature signature = parseSignature(signatureHeader);

        long nowEpoch = Instant.now().getEpochSecond();
        long skew = nowEpoch >= signature.timestamp()
                ? nowEpoch - signature.timestamp() : signature.timestamp() - nowEpoch;
        if (signature.timestamp() <= 0 || skew > toleranceSeconds) {
            Map<String, Object> details = new LinkedHashMap<>();
            details.put("timestamp", signature.timestamp());
            details.put("server_time", nowEpoch);
            details.put("tolerance_seconds", toleranceSeconds);
            throw new ApiException(HttpStatus.UNAUTHORIZED, ErrorCode.STALE_WEBHOOK,
                    "Webhook timestamp is outside the allowed tolerance", details);
        }

        verifyHmac(signature, body);

        JsonNode payload;
        try {
            payload = objectMapper.readTree(body);
        } catch (java.io.IOException ex) {
            throw ApiException.badRequest(ErrorCode.INVALID_WEBHOOK_PAYLOAD, "Webhook body is not valid JSON", null);
        }
        if (payload == null || !payload.isObject()) {
            throw ApiException.badRequest(ErrorCode.INVALID_WEBHOOK_PAYLOAD, "Webhook body must be a JSON object", null);
        }

        String eventId = firstText(payload, "event_id", "eventId", "id");
        String eventType = firstText(payload, "type", "event_type", "eventType");
        if (eventId == null || eventId.isBlank() || eventId.length() > 255) {
            throw ApiException.badRequest(ErrorCode.INVALID_WEBHOOK_PAYLOAD,
                    "event_id (or id) is required and must be at most 255 characters", null);
        }
        if (eventType == null || eventType.isBlank() || eventType.length() > 100) {
            throw ApiException.badRequest(ErrorCode.INVALID_WEBHOOK_PAYLOAD,
                    "type is required and must be at most 100 characters", null);
        }
        eventId = eventId.trim();
        eventType = eventType.trim();

        String rawOrderId = firstText(payload,
                "order_id", "orderId",
                "data.order_id", "data.orderId",
                "data.object.order_id", "data.object.orderId",
                "data.object.metadata.order_id", "data.object.metadata.orderId",
                "data.metadata.order_id", "data.metadata.orderId",
                "metadata.order_id", "metadata.orderId");
        UUID parsedOrderId = parseUuid(rawOrderId);
        String paymentReference = firstText(payload,
                "payment_reference", "payment_id", "paymentId",
                "data.payment_reference", "data.payment_id",
                "data.object.payment_id", "data.object.payment_reference", "data.object.id");

        boolean isPaymentSucceeded = "payment.succeeded".equals(eventType);
        Instant now = Instant.now();

        UUID orderId = null;
        OrderRow lockedOrder = null;
        if (isPaymentSucceeded) {
            if (parsedOrderId == null) {
                throw ApiException.badRequest(ErrorCode.INVALID_WEBHOOK_PAYLOAD,
                        "payment.succeeded requires a valid order_id (top-level or in data/object/metadata)", null);
            }
            orderId = parsedOrderId;
            var found = orders.findByIdForUpdate(orderId);
            if (found.isEmpty()) {
                throw ApiException.notFound("Order referenced by payment webhook was not found");
            }
            lockedOrder = found.get();
        } else if (parsedOrderId != null) {
            // Record the association only when the order exists; unrelated events still dedupe.
            Boolean exists = jdbc.queryForObject(
                    "SELECT EXISTS (SELECT 1 FROM orders WHERE id = ?)", Boolean.class, parsedOrderId);
            orderId = Boolean.TRUE.equals(exists) ? parsedOrderId : null;
        }

        // Deduplicate in the same transaction as the side effect. A concurrent duplicate waits on
        // the primary key, receives 0 rows, and cannot apply the payment twice.
        int inserted = jdbc.update("""
                        INSERT INTO payment_events
                            (event_id, order_id, event_type, payload, signature_timestamp, processing_result)
                        VALUES (?, ?, ?, CAST(? AS jsonb), ?, 'RECEIVED')
                        ON CONFLICT (event_id) DO NOTHING
                        """,
                eventId, orderId, eventType, new String(body, StandardCharsets.UTF_8), signature.timestamp());

        if (inserted == 0) {
            log.info("Ignored duplicate payment webhook event_id={} type={}", eventId, eventType);
            return new WebhookResponse(true, true, eventId, eventType, orderId, "DUPLICATE",
                    lockedOrder == null ? null : lockedOrder.paymentStatus());
        }

        if (!isPaymentSucceeded) {
            jdbc.update("""
                    UPDATE payment_events SET processing_result = 'IGNORED', processed_at = ?
                     WHERE event_id = ?
                    """, DbTime.ts(now), eventId);
            return new WebhookResponse(true, false, eventId, eventType, orderId, "IGNORED", null);
        }

        // Verified payment.succeeded: mark paid, record audit trail, and mark the inbox event processed.
        int updated = orders.markPaymentSucceeded(orderId, paymentReference, now);
        if (updated != 1) {
            throw new IllegalStateException("Order disappeared while applying payment " + eventId);
        }
        Map<String, Object> details = new LinkedHashMap<>();
        details.put("event_id", eventId);
        details.put("payment_reference", paymentReference);
        if (payload.has("amount")) {
            details.put("amount", payload.get("amount").asText());
        }
        orders.insertEvent(orderId, "PAYMENT_SUCCEEDED", null, null, null, null, details);
        jdbc.update("""
                UPDATE payment_events SET processing_result = 'PROCESSED', processed_at = ?
                 WHERE event_id = ?
                """, DbTime.ts(now), eventId);

        final UUID paidOrderId = orderId;
        AfterCommit.run(() -> trackingService.publishOrderUpdate(paidOrderId));
        log.info("Verified payment.succeeded event_id={} applied to order {}", eventId, orderId);
        return new WebhookResponse(true, false, eventId, eventType, orderId, "PROCESSED", "SUCCEEDED");
    }

    // ---------------------------------------------------------------------
    // Signature verification
    // ---------------------------------------------------------------------

    private void verifyHmac(ParsedSignature signature, byte[] rawBody) {
        byte[] expected;
        try {
            Mac mac = Mac.getInstance(HMAC_ALGORITHM);
            mac.init(new SecretKeySpec(webhookSecret, HMAC_ALGORITHM));
            // HMAC is computed over the exact bytes received: ASCII(t) + "." + rawBody.
            mac.update((signature.timestamp() + ".").getBytes(StandardCharsets.US_ASCII));
            mac.update(rawBody);
            expected = mac.doFinal();
        } catch (GeneralSecurityException ex) {
            throw new IllegalStateException("HmacSHA256 is unavailable in this JVM", ex);
        }

        boolean matched = false;
        for (String candidate : signature.v1Candidates()) {
            byte[] provided;
            try {
                if (candidate.length() != 64) {
                    continue;
                }
                provided = HexFormat.of().parseHex(candidate.toLowerCase());
            } catch (IllegalArgumentException ex) {
                continue;
            }
            // Constant-time comparison; evaluate every candidate so timing does not reveal which matched.
            matched |= MessageDigest.isEqual(expected, provided);
        }
        if (!matched) {
            log.warn("Rejected payment webhook with invalid X-Signature");
            throw new ApiException(HttpStatus.UNAUTHORIZED, ErrorCode.INVALID_SIGNATURE,
                    "Webhook signature verification failed", null);
        }
    }

    /**
     * Parses {@code t=<unix>,v1=<hex>[,v1=<hex>...]}. Unknown parts are ignored for forward
     * compatibility, but a signing timestamp and at least one v1 signature are mandatory.
     */
    private ParsedSignature parseSignature(String header) {
        if (header == null || header.isBlank()) {
            throw invalidSignature("Missing X-Signature header");
        }
        Long timestamp = null;
        List<String> v1 = new ArrayList<>();
        for (String rawPart : header.split(",")) {
            String part = rawPart.trim();
            int eq = part.indexOf('=');
            if (eq <= 0 || eq == part.length() - 1) {
                continue;
            }
            String name = part.substring(0, eq).trim();
            String value = part.substring(eq + 1).trim();
            if ("t".equals(name)) {
                try {
                    timestamp = Long.parseLong(value);
                } catch (NumberFormatException ex) {
                    throw invalidSignature("X-Signature has an invalid timestamp");
                }
            } else if ("v1".equals(name) && !value.isEmpty()) {
                v1.add(value);
            }
        }
        if (timestamp == null || v1.isEmpty()) {
            throw invalidSignature("X-Signature must use t=<unix>,v1=<hex>");
        }
        return new ParsedSignature(timestamp, v1);
    }

    private static ApiException invalidSignature(String message) {
        return new ApiException(HttpStatus.UNAUTHORIZED, ErrorCode.INVALID_SIGNATURE, message, null);
    }

    // ---------------------------------------------------------------------
    // Payload helpers
    // ---------------------------------------------------------------------

    /** Returns the first non-blank textual value at the given dot-separated paths. */
    private static String firstText(JsonNode root, String... paths) {
        for (String path : paths) {
            JsonNode current = root;
            for (String segment : path.split("\\.")) {
                if (current == null || !current.isObject()) {
                    current = null;
                    break;
                }
                current = current.get(segment);
            }
            if (current != null && current.isValueNode() && !current.isNull()) {
                String text = current.asText();
                if (text != null && !text.isBlank()) {
                    return text;
                }
            }
        }
        return null;
    }

    private static UUID parseUuid(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return UUID.fromString(raw.trim());
        } catch (IllegalArgumentException ex) {
            return null;
        }
    }

    private record ParsedSignature(long timestamp, List<String> v1Candidates) {
    }
}
