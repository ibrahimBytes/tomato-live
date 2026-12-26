package dev.tomato.auth;

import org.springframework.security.oauth2.jwt.*;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.stereotype.Service;
import java.time.Instant;
import java.time.Duration;
import java.util.UUID;

@Service
public class TokenService {
    private final JwtEncoder encoder;
    public TokenService(JwtEncoder encoder) { this.encoder = encoder; }

    public String issue(UUID id, String role) {
        Instant now = Instant.now();
        var claims = JwtClaimsSet.builder().issuer("tomato-live").subject(id.toString())
            .issuedAt(now).expiresAt(now.plus(Duration.ofHours(24))).claim("role",role).build();
        return encoder.encode(JwtEncoderParameters.from(JwsHeader.with(MacAlgorithm.HS256).build(),claims)).getTokenValue();
    }
}
