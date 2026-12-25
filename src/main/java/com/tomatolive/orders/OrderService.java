package com.tomatolive.orders;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.tomatolive.auth.UserRole;
import com.tomatolive.common.AfterCommit;
import com.tomatolive.common.ApiException;
import com.tomatolive.common.CurrentUser;
import com.tomatolive.common.ErrorCode;
import com.tomatolive.dispatch.DispatchQueue;
import com.tomatolive.tracking.TrackingService;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

/**
 * M2 — order creation, idempotency and the transactional state machine.
 *
 * <p>Concurrency model: every transition locks the order row ({@code SELECT ... FOR UPDATE}),
 * validates the state machine and authorization in memory, then issues a conditional UPDATE.
 * Audit events, rider assignment and capacity release share the same transaction.</p>
 */
@Service
public class OrderService {

    private static final BigDecimal ZERO = new BigDecimal("0.00");

    private final OrderRepository orders;
    private final JdbcTemplate jdbc;
    private final ObjectMapper objectMapper;
    private final DispatchQueue dispatchQueue;
    private final TrackingService trackingService;

    public OrderService(OrderRepository orders, JdbcTemplate jdbc, ObjectMapper objectMapper,
                        DispatchQueue dispatchQueue, TrackingService trackingService) {
        this.orders = orders;
        this.jdbc = jdbc;
        this.objectMapper = objectMapper;
        this.dispatchQueue = dispatchQueue;
        this.trackingService = trackingService;
    }

    /** Result wrapper distinguishing a fresh order from an Idempotency-Key replay. */
    public record CreateResult(OrderResponse order, boolean replayed) {
    }

    /**
     * Creates an order. The {@code (customer_id, idempotency_key)} unique constraint plus
     * {@code ON CONFLICT DO NOTHING} guarantees exactly one order per customer/key even under
     * concurrent duplicate submissions; the original committed row is returned on replay.
     */
    @Transactional
    public CreateResult create(CurrentUser actor, String rawIdempotencyKey, CreateOrderRequest request) {
        UUID customerId = resolveCustomer(actor, request.customerId());
        String idempotencyKey = validateIdempotencyKey(rawIdempotencyKey);

        // Fast path for a committed replay. Concurrent first submissions fall through to the
        // INSERT ... ON CONFLICT, which waits for the competing transaction and returns 0.
        var existing = orders.findByIdempotencyKey(customerId, idempotencyKey);
        if (existing.isPresent()) {
            return new CreateResult(orders.toResponse(existing.get()), true);
        }

        if (request.restaurantId() == null) {
            throw validation("restaurant_id is required", "restaurant_id");
        }
        Boolean restaurantExists = jdbc.queryForObject(
                "SELECT EXISTS (SELECT 1 FROM restaurant_profiles WHERE user_id = ?)", Boolean.class,
                request.restaurantId());
        if (!Boolean.TRUE.equals(restaurantExists)) {
            throw ApiException.notFound("Restaurant not found");
        }

        String deliveryAddress = request.deliveryAddress() == null ? "" : request.deliveryAddress().trim();
        if (deliveryAddress.isEmpty()) {
            throw validation("delivery_address is required", "delivery_address");
        }
        if (deliveryAddress.length() > 1000) {
            throw validation("delivery_address must be at most 1000 characters", "delivery_address");
        }
        if (request.deliveryLat() == null || !Double.isFinite(request.deliveryLat())
                || request.deliveryLat() < -90 || request.deliveryLat() > 90) {
            throw validation("delivery_lat must be between -90 and 90", "delivery_lat");
        }
        if (request.deliveryLng() == null || !Double.isFinite(request.deliveryLng())
                || request.deliveryLng() < -180 || request.deliveryLng() > 180) {
            throw validation("delivery_lng must be between -180 and 180", "delivery_lng");
        }
        String currency = request.currency() == null || request.currency().isBlank()
                ? "USD" : request.currency().trim().toUpperCase(Locale.ROOT);
        if (!currency.matches("[A-Z]{3}")) {
            throw validation("currency must be a 3-letter code", "currency");
        }

        List<OrderItem> items = normalizeItems(request.items());
        Money money = calculateMoney(items, request.subtotal(), request.deliveryFee(), request.total());

        UUID orderId = UUID.randomUUID();
        String itemsJson = serializeItems(items);
        int inserted = orders.insertIdempotent(orderId, customerId, request.restaurantId(),
                money.subtotal(), money.deliveryFee(), money.total(), currency, itemsJson,
                deliveryAddress, request.deliveryLat(), request.deliveryLng(),
                request.notes() == null || request.notes().isBlank() ? null : request.notes().trim(),
                idempotencyKey);

        if (inserted == 0) {
            // Lost an idempotency race: PostgreSQL has already waited for the winner to commit,
            // and READ COMMITTED makes that row visible to this statement.
            OrderRow original = orders.findByIdempotencyKey(customerId, idempotencyKey)
                    .orElseThrow(() -> ApiException.conflict(ErrorCode.DATA_CONFLICT,
                            "Idempotent request could not be resolved; please retry", null));
            return new CreateResult(orders.toResponse(original), true);
        }

        OrderRow created = orders.findById(orderId)
                .orElseThrow(() -> new IllegalStateException("Newly inserted order is missing"));
        Map<String, Object> eventDetails = new LinkedHashMap<>();
        eventDetails.put("total", money.total());
        eventDetails.put("currency", currency);
        eventDetails.put("item_count", items.size());
        orders.insertEvent(orderId, "ORDER_PLACED", null, OrderStatus.PLACED,
                actor.id(), actor.role(), eventDetails);

        AfterCommit.run(() -> trackingService.publishOrderUpdate(orderId));
        return new CreateResult(orders.toResponse(created), false);
    }

    /** Returns an order if the actor is allowed to see it (RBAC + object ownership). */
    public OrderResponse get(UUID orderId, CurrentUser actor) {
        OrderRow order = orders.findById(orderId).orElseThrow(() -> ApiException.notFound("Order not found"));
        if (!canView(order, actor)) {
            throw ApiException.forbidden("You do not have permission to view this order");
        }
        return orders.toResponse(order);
    }

    /**
     * Performs one state machine transition in a single database transaction.
     *
     * <ul>
     *   <li>PLACED → ACCEPTED requires a verified {@code payment.succeeded} webhook.</li>
     *   <li>ACCEPTED → READY enqueues asynchronous dispatch only after commit.</li>
     *   <li>READY → PICKED_UP requires an assigned rider (created by offer acceptance).</li>
     *   <li>DELIVERED and safe CANCELLED release one unit of rider capacity.</li>
     * </ul>
     */
    @Transactional
    public OrderResponse changeStatus(UUID orderId, CurrentUser actor, OrderStatus target) {
        if (target == null) {
            throw validation("status is required", "status");
        }
        OrderRow order = orders.findByIdForUpdate(orderId)
                .orElseThrow(() -> ApiException.notFound("Order not found"));

        authorizeTransition(order, actor, target);

        if (!order.status().canTransitionTo(target)) {
            Map<String, Object> details = new LinkedHashMap<>();
            details.put("order_id", orderId);
            details.put("from", order.status());
            details.put("to", target);
            throw ApiException.conflict(ErrorCode.ILLEGAL_TRANSITION,
                    "Illegal order transition: " + order.status() + " -> " + target, details);
        }

        if (target == OrderStatus.ACCEPTED && !"SUCCEEDED".equals(order.paymentStatus())) {
            Map<String, Object> details = new LinkedHashMap<>();
            details.put("order_id", orderId);
            details.put("payment_status", order.paymentStatus());
            throw ApiException.conflict(ErrorCode.PAYMENT_NOT_VERIFIED,
                    "Order can only be ACCEPTED after a verified payment.succeeded webhook", details);
        }
        if (target == OrderStatus.PICKED_UP && order.riderId() == null) {
            throw ApiException.conflict(ErrorCode.ORDER_NOT_AVAILABLE,
                    "Order cannot be picked up before a rider accepts a dispatch offer", null);
        }

        Instant now = Instant.now();
        UUID assignedRider = order.riderId();
        OrderRow updated = orders.applyTransition(order, target, now);

        // Rider capacity is consumed when an offer is accepted. It is released exactly once
        // here on the terminal transitions that end an assignment.
        if (target == OrderStatus.DELIVERED || target == OrderStatus.CANCELLED) {
            if (target == OrderStatus.CANCELLED) {
                orders.cancelPendingOffers(orderId);
            }
            if (assignedRider != null) {
                orders.releaseRiderCapacity(assignedRider);
            }
        }

        Map<String, Object> details = new LinkedHashMap<>();
        details.put("from", order.status());
        details.put("to", target);
        if (order.riderId() != null) {
            details.put("rider_id", order.riderId());
        }
        orders.insertEvent(orderId, "ORDER_" + target.name(), order.status(), target,
                actor.id(), actor.role(), details);

        AfterCommit.run(() -> {
            trackingService.publishOrderUpdate(orderId);
            if (target == OrderStatus.READY) {
                // Never dispatch synchronously inside the HTTP handler: hand off to Redis.
                dispatchQueue.enqueue(orderId);
            }
        });

        return orders.toResponse(updated);
    }

    // ---------------------------------------------------------------------
    // Authorization helpers
    // ---------------------------------------------------------------------

    private UUID resolveCustomer(CurrentUser actor, UUID requestedCustomerId) {
        if (actor.isCustomer()) {
            if (requestedCustomerId != null && !requestedCustomerId.equals(actor.id())) {
                throw ApiException.forbidden("customer_id must match the authenticated customer");
            }
            return actor.id();
        }
        if (actor.isAdmin()) {
            if (requestedCustomerId == null) {
                throw validation("customer_id is required when an admin places an order", "customer_id");
            }
            Boolean exists = jdbc.queryForObject(
                    "SELECT EXISTS (SELECT 1 FROM customer_profiles WHERE user_id = ?)", Boolean.class,
                    requestedCustomerId);
            if (!Boolean.TRUE.equals(exists)) {
                throw ApiException.notFound("Customer not found");
            }
            return requestedCustomerId;
        }
        throw ApiException.forbidden("Only customers can place orders");
    }

    private void authorizeTransition(OrderRow order, CurrentUser actor, OrderStatus target) {
        boolean allowed = switch (target) {
            case ACCEPTED, READY -> actor.isAdmin() || (actor.isRestaurant() && actor.id().equals(order.restaurantId()));
            case PICKED_UP, DELIVERED -> actor.isAdmin()
                    || (actor.isRider() && order.riderId() != null && actor.id().equals(order.riderId()));
            case CANCELLED -> actor.isAdmin()
                    || (actor.isCustomer() && actor.id().equals(order.customerId()))
                    || (actor.isRestaurant() && actor.id().equals(order.restaurantId()));
            case PLACED -> actor.isAdmin();
        };
        if (!allowed) {
            throw ApiException.forbidden("Role " + actor.role() + " is not allowed to move this order to " + target);
        }
    }

    private boolean canView(OrderRow order, CurrentUser actor) {
        if (actor.isAdmin()) {
            return true;
        }
        if (actor.isCustomer()) {
            return actor.id().equals(order.customerId());
        }
        if (actor.isRestaurant()) {
            return actor.id().equals(order.restaurantId());
        }
        if (actor.isRider()) {
            return actor.id().equals(order.riderId())
                    || (order.riderId() == null && order.status() == OrderStatus.READY);
        }
        return false;
    }

    // ---------------------------------------------------------------------
    // Validation and money normalisation
    // ---------------------------------------------------------------------

    private static String validateIdempotencyKey(String raw) {
        if (raw == null || raw.isBlank()) {
            throw validation("Idempotency-Key header is required", "Idempotency-Key");
        }
        String key = raw.trim();
        if (key.length() > 255) {
            throw validation("Idempotency-Key must be at most 255 characters", "Idempotency-Key");
        }
        return key;
    }

    private static List<OrderItem> normalizeItems(List<OrderItem> rawItems) {
        if (rawItems == null || rawItems.isEmpty()) {
            return List.of();
        }
        List<OrderItem> result = new ArrayList<>(rawItems.size());
        for (int i = 0; i < rawItems.size(); i++) {
            OrderItem item = rawItems.get(i);
            if (item == null) {
                throw validation("items[" + i + "] cannot be null", "items");
            }
            if (item.name() == null || item.name().isBlank()) {
                throw validation("items[" + i + "].name is required", "items");
            }
            if (item.quantity() == null || item.quantity() < 1 || item.quantity() > 999) {
                throw validation("items[" + i + "].quantity must be between 1 and 999", "items");
            }
            if (item.unitPrice() == null || item.unitPrice().signum() < 0
                    || item.unitPrice().compareTo(new BigDecimal("9999999.99")) > 0) {
                throw validation("items[" + i + "].unit_price must be between 0 and 9999999.99", "items");
            }
            result.add(new OrderItem(item.name().trim(), item.quantity(),
                    item.unitPrice().setScale(2, RoundingMode.HALF_UP)));
        }
        return List.copyOf(result);
    }

    /**
     * Normalises all monetary values to scale 2 and guarantees {@code total = subtotal + fee}.
     * If a client supplies an explicit total, it wins and the subtotal is derived so the
     * database invariant always holds.
     */
    private static Money calculateMoney(List<OrderItem> items, BigDecimal rawSubtotal,
                                        BigDecimal rawFee, BigDecimal rawTotal) {
        if (rawFee != null && rawFee.signum() < 0) {
            throw validation("delivery_fee cannot be negative", "delivery_fee");
        }
        if (rawSubtotal != null && rawSubtotal.signum() < 0) {
            throw validation("subtotal cannot be negative", "subtotal");
        }
        if (rawTotal != null && rawTotal.signum() < 0) {
            throw validation("total cannot be negative", "total");
        }

        BigDecimal fee = (rawFee == null ? ZERO : rawFee).setScale(2, RoundingMode.HALF_UP);
        BigDecimal itemsSum = items.isEmpty() ? null : items.stream()
                .map(OrderItem::lineTotal)
                .reduce(ZERO, BigDecimal::add)
                .setScale(2, RoundingMode.HALF_UP);

        if (rawTotal == null && rawSubtotal == null && itemsSum == null) {
            throw validation("Provide items or an explicit subtotal/total", "items");
        }

        BigDecimal total;
        BigDecimal subtotal;
        if (rawTotal != null) {
            total = rawTotal.setScale(2, RoundingMode.HALF_UP);
            if (rawSubtotal != null && rawSubtotal.setScale(2, RoundingMode.HALF_UP).add(fee).compareTo(total) == 0) {
                subtotal = rawSubtotal.setScale(2, RoundingMode.HALF_UP);
            } else {
                subtotal = total.subtract(fee);
            }
        } else {
            subtotal = rawSubtotal != null ? rawSubtotal.setScale(2, RoundingMode.HALF_UP) : itemsSum;
            total = subtotal.add(fee);
        }

        if (subtotal.signum() < 0) {
            throw validation("total cannot be less than delivery_fee", "total");
        }
        if (total.compareTo(new BigDecimal("9999999999.99")) > 0) {
            throw validation("total is too large", "total");
        }
        return new Money(subtotal, fee, total);
    }

    private String serializeItems(List<OrderItem> items) {
        try {
            return objectMapper.writeValueAsString(items);
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException("Could not serialize order items", ex);
        }
    }

    private static ApiException validation(String message, String field) {
        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("field", field);
        detail.put("message", message);
        return ApiException.badRequest(ErrorCode.VALIDATION_ERROR, message, List.of(detail));
    }

    private record Money(BigDecimal subtotal, BigDecimal deliveryFee, BigDecimal total) {
    }
}
