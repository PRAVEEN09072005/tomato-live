package com.tomatolive.rider;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

/** One currently actionable dispatch offer shown to a rider. */
public record OfferSummary(
        UUID offerId,
        UUID orderId,
        UUID riderId,
        String status,
        Instant expiresAt,
        long expiresInSeconds,
        Instant createdAt,
        String restaurantName,
        BigDecimal total,
        String currency,
        String deliveryAddress,
        Double deliveryLat,
        Double deliveryLng,
        Double restaurantLat,
        Double restaurantLng
) {
}
