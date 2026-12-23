package com.tomato;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

import org.springframework.test.context.TestPropertySource;

import static org.assertj.core.api.Assertions.assertThat;

@TestPropertySource(properties = {
        "management.prometheus.metrics.export.enabled=true",
        "tomato.security.public-ops-endpoints=true"
})
class MetricsIT extends IntegrationTestBase {

    @Autowired
    TestRestTemplate rest;

    @Test
    void prometheusExposesAllVitalFewMetricsAndLeaksNoSecrets() {
        ResponseEntity<String> scrape = rest.getForEntity("/actuator/prometheus", String.class);
        assertThat(scrape.getStatusCode()).isEqualTo(HttpStatus.OK);
        String body = scrape.getBody();
        assertThat(body).isNotNull();

        for (String metric : new String[]{
                "dispatch_ready_to_offer_seconds",
                "orders_ready_unassigned",
                "offers_total",
                "slot_drift",
                "riders_online",
                "ping_ingest_seconds",
                "sse_connections",
                "sse_event_lag_seconds",
                "webhook_total",
                "hikaricp_connections_active"
        }) {
            assertThat(body).as("Missing Prometheus metric: %s", metric).contains(metric);
        }

        assertThat(body).doesNotContain(TEST_JWT_SECRET);
        assertThat(body).doesNotContain("whsec_test_only_not_prod");
    }
}
