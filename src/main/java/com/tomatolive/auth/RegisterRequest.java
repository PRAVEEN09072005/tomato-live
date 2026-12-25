package com.tomatolive.auth;

import com.fasterxml.jackson.annotation.JsonAlias;
import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

/** Self-service registration payload. Public registration cannot create ADMIN accounts. */
public record RegisterRequest(
        @NotNull(message = "role is required")
        UserRole role,

        @NotBlank(message = "email is required")
        @Email(message = "email must be a valid address")
        @Size(max = 254, message = "email must be at most 254 characters")
        String email,

        @NotBlank(message = "password is required")
        @Size(min = 8, max = 72, message = "password must be between 8 and 72 characters")
        String password,

        @NotBlank(message = "full_name is required")
        @Size(max = 120, message = "full_name must be at most 120 characters")
        @JsonAlias({"fullName", "name"})
        String fullName,

        @Min(value = 1, message = "capacity must be at least 1")
        @Max(value = 100, message = "capacity must be at most 100")
        Integer capacity,

        @Size(max = 32)
        @JsonAlias({"vehicleType", "vehicle"})
        String vehicleType,

        @Size(max = 140)
        @JsonAlias({"restaurantName", "business_name"})
        String restaurantName,

        @Size(max = 500)
        String address,

        @DecimalMin(value = "-90.0", message = "lat must be at least -90")
        @DecimalMax(value = "90.0", message = "lat must be at most 90")
        Double lat,

        @DecimalMin(value = "-180.0", message = "lng must be at least -180")
        @DecimalMax(value = "180.0", message = "lng must be at most 180")
        Double lng
) {
}
