package com.tomato;

import com.tomato.common.AuthController;
import com.tomato.common.Role;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

class AuthAndSecurityIT extends IntegrationTestBase {

    @Autowired
    TestRestTemplate rest;

    @Autowired
    JdbcTemplate jdbc;

    @Test
    void signupLoginBcryptCost12AndRoleEnforcement() {
        String email = "alice-" + UUID.randomUUID() + "@tomato.test";
        var signup = new AuthController.SignupRequest(email, "StrongPass!123", "Alice", Role.CUSTOMER, null, null);
        ResponseEntity<AuthController.AuthResponse> created = rest.postForEntity("/api/auth/signup", signup, AuthController.AuthResponse.class);
        assertThat(created.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(created.getBody()).isNotNull();
        assertThat(created.getHeaders().getFirst("X-Request-Id")).isNotBlank();

        // Verify BCrypt cost 12 in database (prefix $2a$12$ or $2b$12$)
        String hash = jdbc.queryForObject("SELECT password_hash FROM users WHERE email = ?", String.class, email);
        assertThat(hash).matches("\\$2[ab]\\$12\\$.+");

        // Login works and returns token
        ResponseEntity<AuthController.AuthResponse> loggedIn = rest.postForEntity(
                "/api/auth/login",
                new AuthController.LoginRequest(email, "StrongPass!123"),
                AuthController.AuthResponse.class
        );
        assertThat(loggedIn.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(loggedIn.getBody().token()).isNotBlank();

        // Wrong password returns 401
        ResponseEntity<String> badLogin = rest.postForEntity(
                "/api/auth/login",
                new AuthController.LoginRequest(email, "WrongPassword"),
                String.class
        );
        assertThat(badLogin.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(badLogin.getBody()).contains("UNAUTHENTICATED");

        // Customer cannot access /api/admin/invariants (403)
        HttpHeaders customerHeaders = new HttpHeaders();
        customerHeaders.setBearerAuth(created.getBody().token());
        ResponseEntity<String> forbidden = rest.exchange(
                "/api/admin/invariants", HttpMethod.GET, new HttpEntity<>(customerHeaders), String.class);
        assertThat(forbidden.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(forbidden.getBody()).contains("FORBIDDEN");

        // Unauthenticated returns 401
        ResponseEntity<String> unauth = rest.getForEntity("/api/admin/invariants", String.class);
        assertThat(unauth.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(unauth.getBody()).contains("UNAUTHENTICATED");

        // Unknown route with auth returns uniform 404 JSON
        ResponseEntity<String> notFound = rest.exchange(
                "/api/does-not-exist", HttpMethod.GET, new HttpEntity<>(customerHeaders), String.class);
        assertThat(notFound.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(notFound.getBody()).contains("NOT_FOUND");
    }

    @Test
    void rejectsAdminSelfRegistration() {
        String email = "evil-" + UUID.randomUUID() + "@tomato.test";
        var signup = new AuthController.SignupRequest(email, "StrongPass!123", "EvilAdmin", Role.ADMIN, null, null);
        ResponseEntity<String> res = rest.postForEntity("/api/auth/signup", signup, String.class);
        assertThat(res.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(res.getBody()).contains("FORBIDDEN");

        Integer count = jdbc.queryForObject("SELECT count(*) FROM users WHERE email = ?", Integer.class, email);
        assertThat(count).isZero();
    }

    @Test
    void echoesCallerRequestId() {
        HttpHeaders headers = new HttpHeaders();
        headers.set("X-Request-Id", "req-trace-12345");
        ResponseEntity<String> res = rest.exchange(
                "/api/admin/invariants", HttpMethod.GET, new HttpEntity<>(headers), String.class);
        assertThat(res.getHeaders().getFirst("X-Request-Id")).isEqualTo("req-trace-12345");
        assertThat(res.getBody()).contains("req-trace-12345");
    }
}
