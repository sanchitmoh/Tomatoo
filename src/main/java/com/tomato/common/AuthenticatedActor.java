package com.tomato.common;

import java.util.UUID;

public record AuthenticatedActor(UUID id, Role role) {

    public boolean isAdmin() {
        return role == Role.ADMIN;
    }
}
