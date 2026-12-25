package com.tomatolive.rider;

import java.time.Instant;
import java.util.UUID;

/** Acknowledgement of an ingested rider location ping. */
public record RiderLocationResponse(
        UUID riderId,
        double lat,
        double lng,
        boolean online,
        int onlineTtlSeconds,
        int pingIntervalSeconds,
        int activeOrders,
        int capacity,
        Instant recordedAt
) {
}
