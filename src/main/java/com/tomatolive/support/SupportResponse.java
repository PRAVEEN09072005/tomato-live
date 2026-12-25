package com.tomatolive.support;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Grounded answer returned by {@code POST /api/support/ask}. */
public record SupportResponse(
        String answer,
        UUID orderId,
        String status,
        String paymentStatus,
        DelayReason delayReason,
        long delayMinutes,
        Long etaSeconds,
        Long etaMinutes,
        List<String> toolsUsed,
        Map<String, Object> facts,
        Instant generatedAt
) {
}
