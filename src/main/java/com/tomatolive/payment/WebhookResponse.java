package com.tomatolive.payment;

import java.util.UUID;

/** Result of a verified payment webhook delivery. */
public record WebhookResponse(
        boolean received,
        boolean duplicate,
        String eventId,
        String eventType,
        UUID orderId,
        String result,
        String paymentStatus
) {
}
