package com.tomatolive.dispatch;

import java.time.Instant;
import java.util.UUID;

/** Persistence projection of a {@code dispatch_offers} row. */
public record OfferRow(
        UUID id,
        UUID orderId,
        UUID riderId,
        String status,
        Instant expiresAt,
        Instant respondedAt,
        Instant createdAt
) {
}
