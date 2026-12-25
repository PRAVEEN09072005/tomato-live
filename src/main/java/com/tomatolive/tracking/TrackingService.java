package com.tomatolive.tracking;

import com.tomatolive.config.TomatoProperties;
import com.tomatolive.orders.OrderRepository;
import com.tomatolive.orders.OrderRow;
import com.tomatolive.orders.OrderStatus;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArraySet;

/**
 * M5 — in-process SSE fan-out for live order tracking.
 *
 * <p>Each frame is an unnamed SSE {@code data:} event whose JSON {@code type} discriminates
 * {@code snapshot}, {@code order_status}, {@code rider_location} and {@code ping}. Unnamed frames
 * keep browser {@code EventSource.onmessage} clients simple; the JSON still carries the event type.</p>
 *
 * <p>This registry is node-local. For multi-instance deployments, status/location broadcasts are
 * published to Redis Pub/Sub and every node forwards to its local emitters (see ARCHITECTURE.md).</p>
 */
@Service
public class TrackingService {

    private static final Logger log = LoggerFactory.getLogger(TrackingService.class);

    private final OrderRepository orders;
    private final JdbcTemplate jdbc;
    private final EtaCalculator etaCalculator;
    private final TomatoProperties properties;

    private final ConcurrentHashMap<UUID, CopyOnWriteArraySet<SseEmitter>> subscribers = new ConcurrentHashMap<>();

    public TrackingService(OrderRepository orders, JdbcTemplate jdbc, EtaCalculator etaCalculator,
                           TomatoProperties properties) {
        this.orders = orders;
        this.jdbc = jdbc;
        this.etaCalculator = etaCalculator;
        this.properties = properties;
    }

    /** Registers an SSE client and immediately sends a status + ETA snapshot. */
    public SseEmitter subscribe(UUID orderId) {
        SseEmitter emitter = new SseEmitter(0L);
        subscribers.computeIfAbsent(orderId, key -> new CopyOnWriteArraySet<>()).add(emitter);

        Runnable cleanup = () -> unregister(orderId, emitter);
        emitter.onCompletion(cleanup);
        emitter.onTimeout(cleanup);
        emitter.onError(error -> cleanup.run());

        OrderRow order = orders.findById(orderId).orElse(null);
        if (order != null) {
            Map<String, Object> snapshot = orderPayload("snapshot", order);
            if (!send(orderId, emitter, snapshot)) {
                return emitter;
            }
        }
        return emitter;
    }

    /** Broadcasts the latest order JSON after a committed state change or payment update. */
    public void publishOrderUpdate(UUID orderId) {
        if (!subscribers.containsKey(orderId)) {
            return;
        }
        orders.findById(orderId).ifPresent(order -> broadcast(orderId, orderPayload("order_status", order)));
    }

    /**
     * Broadcasts a rider location ping to every active order currently assigned to that rider.
     * The ETA is recomputed from the incoming coordinates with Haversine on each ping.
     */
    public void publishRiderLocation(UUID riderId, double lat, double lng, Instant pingedAt) {
        if (subscribers.isEmpty()) {
            return;
        }
        List<UUID> orderIds = jdbc.queryForList("""
                SELECT id FROM orders
                 WHERE rider_id = ? AND status IN ('READY', 'PICKED_UP')
                """, UUID.class, riderId);
        for (UUID orderId : orderIds) {
            if (!subscribers.containsKey(orderId)) {
                continue;
            }
            orders.findById(orderId).ifPresent(order -> {
                EtaCalculator.EtaResult eta = etaCalculator.calculate(order, riderId, lat, lng);
                Map<String, Object> payload = new LinkedHashMap<>();
                payload.put("type", "rider_location");
                payload.put("order_id", order.id().toString());
                payload.put("rider_id", riderId.toString());
                payload.put("status", order.status().name());
                payload.put("lat", lat);
                payload.put("lng", lng);
                payload.put("distance_km", eta.distanceKm());
                payload.put("eta_seconds", eta.etaSeconds());
                payload.put("eta_minutes", eta.etaMinutes());
                payload.put("eta", eta);
                payload.put("timestamp", pingedAt.toString());
                broadcast(orderId, payload);
            });
        }
    }

    /** Keeps idle proxies from closing long-lived SSE connections. */
    @Scheduled(fixedDelayString = "${tomato.tracking.heartbeat-interval-ms:15000}")
    public void heartbeat() {
        if (subscribers.isEmpty()) {
            return;
        }
        Map<String, Object> ping = new LinkedHashMap<>();
        ping.put("type", "ping");
        ping.put("timestamp", Instant.now().toString());
        subscribers.keySet().forEach(orderId -> broadcast(orderId, ping));
    }

    public int subscriberCount(UUID orderId) {
        var set = subscribers.get(orderId);
        return set == null ? 0 : set.size();
    }

    // ---------------------------------------------------------------------
    // Payload construction and low-level fan-out
    // ---------------------------------------------------------------------

    private Map<String, Object> orderPayload(String type, OrderRow order) {
        RiderLocation location = riderLocation(order.riderId());
        EtaCalculator.EtaResult eta = etaCalculator.calculate(order, order.riderId(),
                location == null ? null : location.lat(), location == null ? null : location.lng());

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("type", type);
        payload.put("order_id", order.id().toString());
        payload.put("status", order.status().name());
        payload.put("payment_status", order.paymentStatus());
        payload.put("total", order.total());
        payload.put("currency", order.currency());
        if (order.riderId() != null) {
            payload.put("rider_id", order.riderId().toString());
        }
        payload.put("order", orders.toResponse(order));
        payload.put("eta", eta);
        payload.put("timestamp", Instant.now().toString());
        return payload;
    }

    private RiderLocation riderLocation(UUID riderId) {
        if (riderId == null) {
            return null;
        }
        List<RiderLocation> rows = jdbc.query("""
                SELECT current_lat, current_lng FROM riders
                 WHERE user_id = ? AND current_lat IS NOT NULL AND current_lng IS NOT NULL
                """, (rs, rowNum) -> new RiderLocation(rs.getDouble("current_lat"), rs.getDouble("current_lng")),
                riderId);
        return rows.stream().findFirst().orElse(null);
    }

    private void broadcast(UUID orderId, Map<String, Object> payload) {
        var set = subscribers.get(orderId);
        if (set == null) {
            return;
        }
        for (SseEmitter emitter : set) {
            send(orderId, emitter, payload);
        }
    }

    private boolean send(UUID orderId, SseEmitter emitter, Map<String, Object> payload) {
        try {
            emitter.send(SseEmitter.event()
                    .data(payload, MediaType.APPLICATION_JSON)
                    .reconnectTime(3000L));
            return true;
        } catch (IOException | IllegalStateException ex) {
            // Client disconnected (or the emitter already completed): clean up quietly.
            unregister(orderId, emitter);
            try {
                emitter.complete();
            } catch (RuntimeException ignored) {
                // Emitter was already closed.
            }
            log.debug("Dropped SSE subscriber for order {}: {}", orderId, ex.getMessage());
            return false;
        }
    }

    private void unregister(UUID orderId, SseEmitter emitter) {
        subscribers.computeIfPresent(orderId, (key, set) -> {
            set.remove(emitter);
            return set.isEmpty() ? null : set;
        });
    }

    private record RiderLocation(double lat, double lng) {
    }

    /**
     * Reports whether an order is in a status where tracking is meaningful. Exposed for documentation
     * and tests; snapshots are also sent for terminal states.
     */
    public static boolean isLiveStatus(OrderStatus status) {
        return status == OrderStatus.READY || status == OrderStatus.PICKED_UP;
    }
}
