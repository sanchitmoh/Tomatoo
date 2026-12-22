package com.tomato.common;

import io.jsonwebtoken.Claims;
import io.jsonwebtoken.Jws;
import io.jsonwebtoken.JwsHeader;
import io.jsonwebtoken.JwtException;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;
import org.springframework.stereotype.Service;

import javax.crypto.SecretKey;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Date;
import java.util.UUID;

@Service
public class JwtService {

    private static final String ROLE_CLAIM = "role";
    private static final String ALLOWED_ALG = "HS256";

    private final SecretKey key;
    private final Duration ttl;
    private final String issuer;
    private final Clock clock;

    public JwtService(JwtProperties props, Clock clock) {
        this.key = Keys.hmacShaKeyFor(props.secret().getBytes(StandardCharsets.UTF_8));
        this.ttl = Duration.ofHours(props.ttlHours());
        this.issuer = props.issuer();
        this.clock = clock;
    }

    public String mint(UUID userId, Role role) {
        Instant now = clock.now();
        return Jwts.builder()
                .header().add("alg", ALLOWED_ALG).and()
                .issuer(issuer)
                .subject(userId.toString())
                .claim(ROLE_CLAIM, role.value())
                .issuedAt(Date.from(now))
                .expiration(Date.from(now.plus(ttl)))
                .signWith(key, Jwts.SIG.HS256)
                .compact();
    }

    public AuthenticatedActor verify(String token) {
        if (token == null || token.isBlank()) {
            throw new TomatoException(ErrorCode.UNAUTHENTICATED, "Missing token");
        }
        try {
            Jws<Claims> parsed = Jwts.parser()
                    .verifyWith(key)
                    .requireIssuer(issuer)
                    .clock(() -> Date.from(clock.now()))
                    .build()
                    .parseSignedClaims(token);

            JwsHeader header = parsed.getHeader();
            if (!ALLOWED_ALG.equals(header.getAlgorithm())) {
                throw new TomatoException(ErrorCode.UNAUTHENTICATED, "Unsupported JWT algorithm");
            }

            Claims claims = parsed.getPayload();
            UUID userId = UUID.fromString(claims.getSubject());
            Role role = Role.from(claims.get(ROLE_CLAIM, String.class));
            return new AuthenticatedActor(userId, role);
        } catch (TomatoException ex) {
            throw ex;
        } catch (JwtException | IllegalArgumentException ex) {
            throw new TomatoException(ErrorCode.UNAUTHENTICATED, "Invalid or expired token");
        }
    }
}
