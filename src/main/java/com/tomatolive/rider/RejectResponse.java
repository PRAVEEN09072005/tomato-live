package com.tomatolive.rider;

import java.util.UUID;

/** Result of a rider explicitly rejecting an offer; the order is re-queued for the next rider. */
public record RejectResponse(
        UUID offerId,
        UUID orderId,
        UUID riderId,
        String status,
        String offerStatus,
        String orderStatus,
        boolean redispatchQueued
) {
}
