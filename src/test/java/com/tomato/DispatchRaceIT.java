package com.tomato;

import com.tomato.common.JwtService;
import com.tomato.dispatch.DispatchWorker;
import com.tomato.dispatch.OfferService;
import com.tomato.fleet.LocationStore;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static com.tomato.Phase2TestFixtures.createCustomer;
import static com.tomato.Phase2TestFixtures.createRestaurant;
import static com.tomato.Phase3TestFixtures.clearRedis;
import static com.tomato.Phase3TestFixtures.insertOnlineRider;
import static com.tomato.Phase3TestFixtures.insertPaidReadyOrder;
import static org.assertj.core.api.Assertions.assertThat;

@TestPropertySource(properties = "tomato.dispatch.schedulers-enabled=false")
class DispatchRaceIT extends IntegrationTestBase {

    @Autowired JdbcTemplate jdbc;
    @Autowired StringRedisTemplate redis;
    @Autowired LocationStore locationStore;
    @Autowired DispatchWorker worker;
    @Autowired OfferService offerService;
    @Autowired JwtService jwt;

    @BeforeEach
    void resetRedis() {
        clearRedis(redis);
    }

    @Test
    void fiftyThreadsOverHundredOrdersAndTwentyRidersNeverViolateInvariants() throws Exception {
        var customer = createCustomer(jdbc, jwt);
        var restaurant = createRestaurant(jdbc, jwt, 19.0760, 72.8777);

        List<UUID> riders = new ArrayList<>();
        for (int i = 0; i < 20; i++) {
            riders.add(insertOnlineRider(jdbc, locationStore, 2, 19.0760 + (i * 0.0002), 72.8777));
        }
        for (int i = 0; i < 100; i++) {
            insertPaidReadyOrder(jdbc, customer.id(), restaurant.id(), 19.0760, 72.8777);
        }

        // 50 concurrent worker threads hammering the queue
        var gate = new CountDownLatch(1);
        try (var exec = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<?>> futures = new ArrayList<>();
            for (int t = 0; t < 50; t++) {
                futures.add(exec.submit(() -> {
                    gate.await();
                    for (int k = 0; k < 5; k++) {
                        worker.runOnce();
                    }
                    return null;
                }));
            }
            gate.countDown();
            for (Future<?> f : futures) f.get();
        }

        // Exactly 20 riders × capacity 2 = 40 offers created, zero over capacity, zero duplicate order offers.
        String placeholders = String.join(",", riders.stream().map(id -> "?").toList());
        Integer pending = jdbc.queryForObject(
                "SELECT count(*) FROM offers WHERE status = 'PENDING' AND rider_id IN (" + placeholders + ")",
                Integer.class,
                riders.toArray()
        );
        assertThat(pending).isEqualTo(40);

        Integer overCapacity = jdbc.queryForObject(
                "SELECT count(*) FROM riders WHERE reserved > capacity OR reserved < 0", Integer.class);
        assertThat(overCapacity).isZero();

        assertThat(invariantService.checkAll().allZero()).isTrue();
    }
}
