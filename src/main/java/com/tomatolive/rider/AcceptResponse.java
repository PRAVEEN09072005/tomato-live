package com.tomatolive.rider;

import com.tomatolive.orders.OrderResponse;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

/**
 * Successful acceptance result. Top-level {@code status} is the offer status ({@code ACCEPTED});
 * the nested {@code order} is the canonical updated Order JSON (id, status=READY, total, rider_id).
 */
public record AcceptResponse(
        UUID offerId,
        UUID orderId,
        UUID riderId,
        String status,
        String offerStatus,
        String orderStatus,
        UUID orderRiderId,
        BigDecimal total,
        String currency,
        int activeOrders,
        int capacity,
        boolean assigned,
        Instant acceptedAt,
        Instant offerExpiresAt,
        OrderResponse order
) {
}
