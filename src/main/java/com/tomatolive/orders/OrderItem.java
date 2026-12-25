package com.tomatolive.orders;

import com.fasterxml.jackson.annotation.JsonAlias;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

import java.math.BigDecimal;

/** One line item of an order. Unknown extra client fields are ignored. */
@JsonIgnoreProperties(ignoreUnknown = true)
public record OrderItem(
        @NotBlank(message = "item name is required")
        @Size(max = 140, message = "item name must be at most 140 characters")
        String name,

        @NotNull(message = "item quantity is required")
        @Min(value = 1, message = "item quantity must be at least 1")
        @Max(value = 999, message = "item quantity must be at most 999")
        Integer quantity,

        @NotNull(message = "item unit_price is required")
        @DecimalMin(value = "0.00", message = "item unit_price cannot be negative")
        @DecimalMax(value = "9999999.99", message = "item unit_price is too large")
        @JsonAlias({"price"})
        BigDecimal unitPrice
) {
    public BigDecimal lineTotal() {
        return unitPrice.multiply(BigDecimal.valueOf(quantity));
    }
}
