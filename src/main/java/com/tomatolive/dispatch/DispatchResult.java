package com.tomatolive.dispatch;

import java.util.UUID;

/** Outcome of one asynchronous dispatch attempt. */
public record DispatchResult(String outcome, UUID orderId, UUID offerId, UUID riderId) {

    public boolean offered() {
        return "OFFERED".equals(outcome);
    }
}
