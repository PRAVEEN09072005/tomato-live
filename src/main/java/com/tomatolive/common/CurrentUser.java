package com.tomatolive.common;

import com.tomatolive.auth.UserRole;

import java.util.UUID;

/** Immutable authenticated principal reconstructed from verified JWT claims. */
public record CurrentUser(UUID id, String email, String fullName, UserRole role) {

    public boolean isAdmin() {
        return role == UserRole.ADMIN;
    }

    public boolean isCustomer() {
        return role == UserRole.CUSTOMER;
    }

    public boolean isRestaurant() {
        return role == UserRole.RESTAURANT;
    }

    public boolean isRider() {
        return role == UserRole.RIDER;
    }
}
