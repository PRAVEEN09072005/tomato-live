package com.tomatolive.orders;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

/** Internal row projection of {@code orders}; {@code itemsJson} is mapped to DTOs at the boundary. */
public record OrderRow(
        UUID id,
        UUID customerId,
        UUID restaurantId,
        UUID riderId,
        OrderStatus status,
        String paymentStatus,
        String paymentReference,
        BigDecimal subtotal,
        BigDecimal deliveryFee,
        BigDecimal total,
        String currency,
        String itemsJson,
        String deliveryAddress,
        double deliveryLat,
        double deliveryLng,
        String notes,
        String idempotencyKey,
        Instant acceptedAt,
        Instant readyAt,
        Instant pickedUpAt,
        Instant deliveredAt,
        Instant cancelledAt,
        Instant createdAt,
        Instant updatedAt
) {
}
