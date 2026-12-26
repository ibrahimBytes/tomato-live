package dev.tomato.auth;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.security.oauth2.jwt.JwtException;
import static org.junit.jupiter.api.Assertions.*;

class TokenServiceTest {
    private static final String SECRET = "unit-test-only-long-secret-with-at-least-32-bytes";
    @Test void signedTokensRoundTripAndRejectWrongSignature() {
        var config = new SecurityConfig();
        var key = config.jwtKey(SECRET);
        var service = new TokenService(config.jwtEncoder(key));
        UUID id = UUID.randomUUID();
        String encoded = service.issue(id,"RIDER");
        var jwt = config.jwtDecoder(key).decode(encoded);
        assertEquals(id.toString(),jwt.getSubject());
        assertEquals("RIDER",jwt.getClaimAsString("role"));
        var wrongKey = config.jwtKey("another-secret-which-is-also-at-least-32-bytes");
        assertThrows(JwtException.class, () -> config.jwtDecoder(wrongKey).decode(encoded));
    }
    @Test void invalidActorRoleRejected() {
        var config = new SecurityConfig();
        var key = config.jwtKey(SECRET);
        var service = new TokenService(config.jwtEncoder(key));
        String encoded = service.issue(UUID.randomUUID(),"OWNER");
        assertThrows(JwtException.class, () -> config.jwtDecoder(key).decode(encoded));
    }
}
