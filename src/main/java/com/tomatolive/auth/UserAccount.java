package com.tomatolive.auth;

import java.util.UUID;

/** Persistence projection of a row in {@code users}. */
public record UserAccount(UUID id, String email, String passwordHash, String fullName, UserRole role, boolean enabled) {
}
