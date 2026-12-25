package com.tomatolive.orders;

import com.fasterxml.jackson.annotation.JsonAlias;
import jakarta.validation.constraints.NotNull;

/** Body of {@code POST /api/orders/{id}/status}; accepts {@code status} or {@code to_status}. */
public record UpdateStatusRequest(
        @NotNull(message = "status is required")
        @JsonAlias({"to_status", "next_status"})
        OrderStatus status
) {
}
