package com.tomato;

import com.tomato.common.JwtService;
import com.tomato.common.Role;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

@TestPropertySource(properties = "tomato.rate-limit.enabled=true")
class RateLimitIT extends IntegrationTestBase {

    @Autowired TestRestTemplate rest;
    @Autowired JdbcTemplate jdbc;
    @Autowired JwtService jwt;

    @Test
    void riderPingBucketAllowsBurstOf5ThenReturns429WithRetryAfter() {
        UUID riderId = UUID.randomUUID();
        jdbc.update("INSERT INTO users (id, role, name) VALUES (?, 'rider', 'rl-rider')", riderId);
        jdbc.update("INSERT INTO riders (id, capacity, reserved) VALUES (?, 2, 0)", riderId);
        String token = jwt.mint(riderId, Role.RIDER);

        HttpHeaders h = new HttpHeaders();
        h.setContentType(MediaType.APPLICATION_JSON);
        h.setBearerAuth(token);
        HttpEntity<String> entity = new HttpEntity<>("{\"lat\":19.076,\"lng\":72.877}", h);

        // First 5 pings succeed (burst 5)
        for (int i = 0; i < 5; i++) {
            ResponseEntity<String> res = rest.postForEntity("/api/riders/" + riderId + "/location", entity, String.class);
            assertThat(res.getStatusCode()).isEqualTo(HttpStatus.ACCEPTED);
        }

        // 6th immediate ping is rate-limited with 429 RATE_LIMITED + Retry-After header
        ResponseEntity<String> limited = rest.postForEntity("/api/riders/" + riderId + "/location", entity, String.class);
        assertThat(limited.getStatusCode()).isEqualTo(HttpStatus.TOO_MANY_REQUESTS);
        assertThat(limited.getHeaders().getFirst("Retry-After")).isNotBlank();
        assertThat(limited.getBody()).contains("RATE_LIMITED");
    }
}
