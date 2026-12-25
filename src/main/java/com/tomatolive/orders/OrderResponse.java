package com.tomatolive.orders;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * Canonical order JSON. {@code id}, {@code status} and {@code total} are always present.
 */
public record OrderResponse(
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
        List<OrderItem> items,
        String deliveryAddress,
        Double deliveryLat,
        Double deliveryLng,
        String notes,
        Instant acceptedAt,
        Instant readyAt,
        Instant pickedUpAt,
        Instant deliveredAt,
        Instant cancelledAt,
        Instant createdAt,
        Instant updatedAt
) {
}
