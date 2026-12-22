package com.tomato.common;

import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class JwtServiceTest {

    private static final String SECRET = "unit-test-secret-that-is-well-over-32-bytes-long";
    private static final String OTHER_SECRET = "other-secret-that-is-also-well-over-32-bytes-long";

    private final MutableClock clock = new MutableClock(Instant.parse("2026-12-22T09:00:00Z"));
    private final JwtService jwtService = new JwtService(new JwtProperties(SECRET, 12, "tomato-live"), clock);

    @Test
    void mintAndVerifyRoundTrip() {
        UUID userId = UUID.randomUUID();
        String token = jwtService.mint(userId, Role.RIDER);

        AuthenticatedActor actor = jwtService.verify(token);
        assertThat(actor.id()).isEqualTo(userId);
        assertThat(actor.role()).isEqualTo(Role.RIDER);
    }

    @Test
    void rejectsExpiredToken() {
        String token = jwtService.mint(UUID.randomUUID(), Role.CUSTOMER);
        clock.advance(Duration.ofHours(12).plusSeconds(1));

        assertThatThrownBy(() -> jwtService.verify(token))
                .isInstanceOf(TomatoException.class)
                .extracting(e -> ((TomatoException) e).code())
                .isEqualTo(ErrorCode.UNAUTHENTICATED);
    }

    @Test
    void rejectsWrongSignature() {
        JwtService other = new JwtService(new JwtProperties(OTHER_SECRET, 12, "tomato-live"), clock);
        String forged = other.mint(UUID.randomUUID(), Role.ADMIN);

        assertThatThrownBy(() -> jwtService.verify(forged))
                .isInstanceOf(TomatoException.class)
                .extracting(e -> ((TomatoException) e).code())
                .isEqualTo(ErrorCode.UNAUTHENTICATED);
    }

    @Test
    void rejectsWrongIssuer() {
        JwtService otherIssuer = new JwtService(new JwtProperties(SECRET, 12, "evil-issuer"), clock);
        String token = otherIssuer.mint(UUID.randomUUID(), Role.ADMIN);

        assertThatThrownBy(() -> jwtService.verify(token))
                .isInstanceOf(TomatoException.class)
                .extracting(e -> ((TomatoException) e).code())
                .isEqualTo(ErrorCode.UNAUTHENTICATED);
    }

    @Test
    void rejectsAlgNoneToken() {
        String header = Base64.getUrlEncoder().withoutPadding().encodeToString("{\"alg\":\"none\"}".getBytes());
        String payload = Base64.getUrlEncoder().withoutPadding()
                .encodeToString(("{\"sub\":\"" + UUID.randomUUID() + "\",\"role\":\"admin\",\"iss\":\"tomato-live\"}").getBytes());
        String unsigned = header + "." + payload + ".";

        assertThatThrownBy(() -> jwtService.verify(unsigned))
                .isInstanceOf(TomatoException.class)
                .extracting(e -> ((TomatoException) e).code())
                .isEqualTo(ErrorCode.UNAUTHENTICATED);
    }

    @Test
    void rejectsBlankAndGarbageToken() {
        assertThatThrownBy(() -> jwtService.verify(""))
                .isInstanceOf(TomatoException.class);
        assertThatThrownBy(() -> jwtService.verify("not.a.jwt"))
                .isInstanceOf(TomatoException.class);
    }
}
