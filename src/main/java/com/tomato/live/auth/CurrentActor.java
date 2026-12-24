package com.tomato.live.auth;

import com.tomato.live.common.error.ApiException;
import org.springframework.security.oauth2.jwt.Jwt;

import java.util.List;
import java.util.UUID;

public record CurrentActor(UUID id, Role role) {

    public static CurrentActor from(Jwt jwt) {
        UUID id = UUID.fromString(jwt.getSubject());
        List<String> roles = jwt.getClaimAsStringList("roles");
        if (roles == null || roles.isEmpty()) {
            throw ApiException.forbidden("MISSING_ROLE", "Token does not contain a valid role");
        }
        return new CurrentActor(id, Role.valueOf(roles.getFirst()));
    }

    public boolean isAdmin() {
        return role == Role.ADMIN;
    }
}
