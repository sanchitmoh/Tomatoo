package com.tomato;

import com.tomato.common.InvariantService;
import org.junit.jupiter.api.AfterEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

import org.springframework.test.context.TestPropertySource;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@TestPropertySource(properties = {
        "tomato.dispatch.schedulers-enabled=false",
        "tomato.rate-limit.enabled=false",
        "tomato.ordering.allow-client-prices=true"
})
public abstract class IntegrationTestBase {

    static final String TEST_JWT_SECRET = "test-jwt-secret-key-must-be-at-least-32-bytes-long!!";

    @SuppressWarnings("resource")
    protected static final PostgreSQLContainer<?> POSTGRES =
            new PostgreSQLContainer<>(DockerImageName.parse("postgres:16-alpine"))
                    .withDatabaseName("tomato_test")
                    .withUsername("tomato")
                    .withPassword("tomato_test");

    @SuppressWarnings("resource")
    protected static final GenericContainer<?> REDIS =
            new GenericContainer<>(DockerImageName.parse("redis:7-alpine"))
                    .withExposedPorts(6379);

    static {
        POSTGRES.start();
        REDIS.start();
    }

    @Autowired
    protected InvariantService invariantService;

    @DynamicPropertySource
    static void registerProps(DynamicPropertyRegistry registry) {
        registry.add("DATABASE_URL", POSTGRES::getJdbcUrl);
        registry.add("DATABASE_USERNAME", POSTGRES::getUsername);
        registry.add("DATABASE_PASSWORD", POSTGRES::getPassword);
        registry.add("REDIS_URL", () -> "redis://" + REDIS.getHost() + ":" + REDIS.getMappedPort(6379));
        registry.add("JWT_SECRET", () -> TEST_JWT_SECRET);
        registry.add("WEBHOOK_SECRET", () -> "whsec_test_only_not_prod");
    }

    @AfterEach
    void assertInvariantsHold() {
        var report = invariantService.checkAll();
        assertThat(report.allZero())
                .as("All 5 DB invariants must remain 0 after every test, got: %s", report)
                .isTrue();
    }
}
