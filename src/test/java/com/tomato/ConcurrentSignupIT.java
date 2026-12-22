package com.tomato;

import com.tomato.common.AuthController;
import com.tomato.common.Role;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.ResponseEntity;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

class ConcurrentSignupIT extends IntegrationTestBase {

    @Autowired
    TestRestTemplate rest;

    @Test
    void twentyParallelSignupsWithSameEmailProduceExactlyOne201() throws Exception {
        String email = "race-" + UUID.randomUUID() + "@tomato.test";
        var req = new AuthController.SignupRequest(email, "RacePass!123", "Racer", Role.CUSTOMER, null, null);
        int threads = 20;
        var gate = new CountDownLatch(1);
        var created = new AtomicInteger();
        var conflicts = new AtomicInteger();
        var unexpected = new AtomicInteger();

        try (var exec = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<?>> futures = new ArrayList<>();
            for (int i = 0; i < threads; i++) {
                futures.add(exec.submit(() -> {
                    gate.await();
                    ResponseEntity<String> res = rest.postForEntity("/api/auth/signup", req, String.class);
                    int code = res.getStatusCode().value();
                    if (code == 201) created.incrementAndGet();
                    else if (code == 409) conflicts.incrementAndGet();
                    else unexpected.incrementAndGet();
                    return null;
                }));
            }
            gate.countDown();
            for (Future<?> f : futures) f.get();
        }

        assertThat(created.get()).isEqualTo(1);
        assertThat(conflicts.get()).isEqualTo(threads - 1);
        assertThat(unexpected.get()).isZero();
    }
}
