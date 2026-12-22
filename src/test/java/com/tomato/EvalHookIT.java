package com.tomato;

import com.tomato.eval.EvalController;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.TestPropertySource;

import static org.assertj.core.api.Assertions.assertThat;

@TestPropertySource(properties = "tomato.eval.enabled=true")
class EvalHookIT extends IntegrationTestBase {

    @Autowired
    TestRestTemplate rest;

    @Autowired
    StringRedisTemplate redis;

    @Test
    void createsActorsWithoutMarkingRidersOnline() {
        var req = new EvalController.EvalActorsRequest(2, 2, 3, 2, new EvalController.Near(19.076, 72.877));
        ResponseEntity<EvalController.EvalActorsResponse> res =
                rest.postForEntity("/api/eval/actors", req, EvalController.EvalActorsResponse.class);

        assertThat(res.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(res.getBody()).isNotNull();
        assertThat(res.getBody().customers()).hasSize(2);
        assertThat(res.getBody().restaurants()).hasSize(2);
        assertThat(res.getBody().riders()).hasSize(3);
        assertThat(res.getBody().admin().token()).isNotBlank();

        // Riders must NOT be online in Redis before their first ping
        for (var rider : res.getBody().riders()) {
            assertThat(redis.opsForZSet().score("riders:seen", rider.id().toString())).isNull();
            assertThat(redis.opsForZSet().score("geo:riders", rider.id().toString())).isNull();
        }

        // Returned admin token works immediately on /api/admin/invariants
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(res.getBody().admin().token());
        ResponseEntity<String> inv = rest.exchange("/api/admin/invariants", HttpMethod.GET, new HttpEntity<>(headers), String.class);
        assertThat(inv.getStatusCode()).isEqualTo(HttpStatus.OK);
    }
}
