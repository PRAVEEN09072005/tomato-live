package com.tomatolive.orders;

import com.fasterxml.jackson.annotation.JsonAlias;
import jakarta.validation.Valid;
import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Size;

import java.math.BigDecimal;
import java.util.List;

/**
 * Order creation payload. Either {@code items} or a monetary total/subtotal is required;
 * monetary fields are validated and normalised in {@link OrderService}.
 */
public record CreateOrderRequest(
        @JsonAlias({"restaurantId"})
        java.util.UUID restaurantId,

        @JsonAlias({"customerId"})
        java.util.UUID customerId,

        @Valid
        @Size(max = 100, message = "an order can contain at most 100 items")
        List<OrderItem> items,

        @DecimalMin(value = "0.00", message = "subtotal cannot be negative")
        @DecimalMax(value = "9999999999.99", message = "subtotal is too large")
        BigDecimal subtotal,

        @JsonAlias({"deliveryFee"})
        @DecimalMin(value = "0.00", message = "delivery_fee cannot be negative")
        @DecimalMax(value = "9999999999.99", message = "delivery_fee is too large")
        BigDecimal deliveryFee,

        @JsonAlias({"totalAmount", "total_amount"})
        @DecimalMin(value = "0.00", message = "total cannot be negative")
        @DecimalMax(value = "9999999999.99", message = "total is too large")
        BigDecimal total,

        @Size(min = 3, max = 3, message = "currency must be a 3-letter code")
        String currency,

        @JsonAlias({"deliveryAddress", "address"})
        String deliveryAddress,

        @JsonAlias({"deliveryLat", "lat"})
        Double deliveryLat,

        @JsonAlias({"deliveryLng", "lng"})
        Double deliveryLng,

        @Size(max = 1000, message = "notes must be at most 1000 characters")
        String notes
) {
}
