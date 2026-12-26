package dev.tomato.auth;

import dev.tomato.common.ApiException;
import java.util.Arrays;
import java.util.UUID;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;

public record Actor(UUID id, String role) {
    public static Actor current() {
        var authentication = SecurityContextHolder.getContext().getAuthentication();
        if (!(authentication instanceof JwtAuthenticationToken jwt) || !jwt.isAuthenticated())
            throw ApiException.unauthorized("Bearer token required");
        try {
            String role = jwt.getToken().getClaimAsString("role");
            if (!java.util.Set.of("CUSTOMER","RESTAURANT","RIDER","ADMIN").contains(role))
                throw ApiException.unauthorized("Invalid token role");
            return new Actor(UUID.fromString(jwt.getToken().getSubject()), role);
        } catch (IllegalArgumentException | NullPointerException e) {
            throw ApiException.unauthorized("Invalid token claims");
        }
    }

    public void require(String... roles) {
        if (Arrays.stream(roles).noneMatch(r -> r.equalsIgnoreCase(role)))
            throw ApiException.forbidden("Actor role not allowed");
    }

    /** Checks ownership; admins may inspect resources without actor-specific ownership. */
    public void requireOwner(UUID owner) {
        if (!"ADMIN".equals(role) && !id.equals(owner))
            throw ApiException.forbidden("Resource does not belong to this actor");
    }
}
