package com.tomato;

import com.tomato.common.InvariantService;
import com.tomato.common.JwtService;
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

class InvariantEndpointIT extends IntegrationTestBase {

    @Autowired
    TestRestTemplate rest;

    @Autowired
    JwtService jwtService;

    @Autowired
    JdbcTemplate jdbc;

    @Test
    void reportsZeroWhenHealthyAndDetectsSlotDrift() {
        String adminToken = jwtService.mint(UUID.randomUUID(), Role.ADMIN);
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(adminToken);

        ResponseEntity<InvariantService.InvariantReport> clean = rest.exchange(
                "/api/admin/invariants", HttpMethod.GET, new HttpEntity<>(headers), InvariantService.InvariantReport.class);
        assertThat(clean.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(clean.getBody()).isNotNull();
        assertThat(clean.getBody().allZero()).isTrue();

        // Seed a rider with reserved=1 and no live offers -> slot_drift must report 1
        UUID riderId = UUID.randomUUID();
        jdbc.update("INSERT INTO users (id, role, name) VALUES (?, 'rider', 'drift-rider')", riderId);
        jdbc.update("INSERT INTO riders (id, capacity, reserved) VALUES (?, 2, 1)", riderId);
        try {
            var drifted = invariantService.checkAll();
            assertThat(drifted.slotDrift()).isEqualTo(1);
        } finally {
            jdbc.update("UPDATE riders SET reserved = 0 WHERE id = ?", riderId);
        }
    }
}
