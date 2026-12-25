package com.tomatolive.orders;

import com.fasterxml.jackson.annotation.JsonCreator;

import java.util.Locale;

/**
 * Order lifecycle:
 * {@code PLACED -> ACCEPTED -> READY -> PICKED_UP -> DELIVERED}.
 * A safe cancellation may happen before {@code PICKED_UP} (PLACED, ACCEPTED or READY).
 */
public enum OrderStatus {
    PLACED,
    ACCEPTED,
    READY,
    PICKED_UP,
    DELIVERED,
    CANCELLED;

    /** Returns true only for edges explicitly allowed by the state machine. */
    public boolean canTransitionTo(OrderStatus target) {
        if (target == null) {
            return false;
        }
        return switch (this) {
            case PLACED -> target == ACCEPTED || target == CANCELLED;
            case ACCEPTED -> target == READY || target == CANCELLED;
            case READY -> target == PICKED_UP || target == CANCELLED;
            case PICKED_UP -> target == DELIVERED;
            case DELIVERED, CANCELLED -> false;
        };
    }

    public boolean isCancellationAllowed() {
        return this == PLACED || this == ACCEPTED || this == READY;
    }

    @JsonCreator
    public static OrderStatus from(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new IllegalArgumentException("status is required");
        }
        return OrderStatus.valueOf(raw.trim().toUpperCase(Locale.ROOT));
    }
}
