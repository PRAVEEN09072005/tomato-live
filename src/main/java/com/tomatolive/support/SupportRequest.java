package com.tomatolive.support;

import com.fasterxml.jackson.annotation.JsonAlias;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

import java.util.UUID;

/** Support question payload; {@code order_id} may be supplied directly or embedded in the question. */
public record SupportRequest(
        @NotBlank(message = "question is required")
        @Size(max = 2000, message = "question must be at most 2000 characters")
        @JsonAlias({"message", "query", "prompt"})
        String question,

        @JsonAlias("orderId")
        UUID orderId
) {
}
