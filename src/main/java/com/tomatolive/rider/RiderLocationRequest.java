package com.tomatolive.rider;

import com.fasterxml.jackson.annotation.JsonAlias;
import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.NotNull;

/** A single rider GPS ping (the mobile client sends one roughly every 5 seconds). */
public record RiderLocationRequest(
        @NotNull(message = "lat is required")
        @DecimalMin(value = "-90.0", message = "lat must be at least -90")
        @DecimalMax(value = "90.0", message = "lat must be at most 90")
        @JsonAlias({"latitude"})
        Double lat,

        @NotNull(message = "lng is required")
        @DecimalMin(value = "-180.0", message = "lng must be at least -180")
        @DecimalMax(value = "180.0", message = "lng must be at most 180")
        @JsonAlias({"longitude", "lon"})
        Double lng
) {
}
