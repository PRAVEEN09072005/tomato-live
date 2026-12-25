package com.tomatolive.auth;

import java.time.Instant;
import java.util.UUID;

/**
 * Authenticated actor returned by register/login/eval. The domain actor id ({@code id}) is
 * identical to {@code user_id}; role-specific ids are included for convenience.
 * Both {@code token} and {@code access_token} carry the same JWT for client compatibility.
 */
public record ActorResponse(
        UUID id,
        UUID actorId,
        UUID userId,
        String email,
        String fullName,
        String role,
        String token,
        String accessToken,
        String tokenType,
        long expiresIn,
        Instant tokenExpiresAt,
        Integer capacity,
        String vehicleType,
        String restaurantName,
        UUID customerId,
        UUID restaurantId,
        UUID riderId
) {
}
