package com.tomatolive.auth;

import com.fasterxml.jackson.annotation.JsonCreator;

import java.util.Locale;

/** RBAC roles. JSON accepts case-insensitive values such as {@code "customer"} or {@code "CUSTOMER"}. */
public enum UserRole {
    CUSTOMER,
    RESTAURANT,
    RIDER,
    ADMIN;

    @JsonCreator
    public static UserRole from(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new IllegalArgumentException("role is required");
        }
        String normalized = raw.trim().toUpperCase(Locale.ROOT);
        if (normalized.startsWith("ROLE_")) {
            normalized = normalized.substring("ROLE_".length());
        }
        return UserRole.valueOf(normalized);
    }
}
