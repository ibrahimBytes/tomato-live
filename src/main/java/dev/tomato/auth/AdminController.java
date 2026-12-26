package dev.tomato.auth;

import dev.tomato.common.ApiException;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Set;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import io.swagger.v3.oas.annotations.Operation;

/**
 * Optional machine-to-machine provisioning for non-eval deployments. The operator
 * configures a high-entropy bootstrap key and creates roles via an admin JWT.
 * This intentionally is not a consumer password/identity provider.
 */
@RestController
public class AdminController {
    private final JdbcTemplate jdbc;
    private final TokenService tokens;
    private final String bootstrap;
    public AdminController(JdbcTemplate jdbc, TokenService tokens,
                           @Value("${ADMIN_BOOTSTRAP_SECRET:}") String bootstrap) {
        this.jdbc=jdbc; this.tokens=tokens; this.bootstrap=bootstrap;
    }
    public record Provision(@NotBlank String role, @Min(1) @Max(100) Integer capacity) {}
    public record Token(UUID id,String role,String token) {}

    @PostMapping("/api/auth/admin/token")
    @Operation(summary="Bootstrap admin JWT (disabled without operator secret)",security={})
    @Transactional
    public Token adminToken(@RequestHeader(value="X-Admin-Bootstrap",required=false) String supplied) {
        if (bootstrap.isBlank()) throw ApiException.notFound("Admin bootstrap disabled");
        if (bootstrap.getBytes(StandardCharsets.UTF_8).length < 32)
            throw ApiException.notFound("Admin bootstrap disabled");
        if (supplied == null || !MessageDigest.isEqual(bootstrap.getBytes(StandardCharsets.UTF_8),
                supplied.getBytes(StandardCharsets.UTF_8)))
            throw ApiException.unauthorized("Invalid bootstrap secret");
        return create("ADMIN",null);
    }

    @PostMapping("/api/admin/actors")
    @Transactional
    public Token provision(@Valid @RequestBody Provision request) {
        Actor.current().require("ADMIN");
        if (!Set.of("CUSTOMER","RESTAURANT","RIDER").contains(request.role()))
            throw ApiException.badRequest("role must be CUSTOMER, RESTAURANT or RIDER");
        if (!request.role().equals("RIDER") && request.capacity()!=null)
            throw ApiException.badRequest("capacity applies only to riders");
        return create(request.role(),request.capacity());
    }
    private Token create(String role,Integer capacity) {
        UUID id=UUID.randomUUID();
        jdbc.update("INSERT INTO actors(id,role) VALUES (?,?)",id,role);
        if (role.equals("RIDER")) jdbc.update("INSERT INTO riders(id,capacity) VALUES (?,?)",
            id,capacity==null ? 1 : capacity);
        return new Token(id,role,tokens.issue(id,role));
    }
}
