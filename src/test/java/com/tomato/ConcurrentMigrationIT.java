package com.tomato;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.assertj.core.api.Assertions.assertThat;

class ConcurrentMigrationIT {

    @Test
    void twoInstancesMigratingSimultaneouslySerializeCleanly() throws Exception {
        try (PostgreSQLContainer<?> pg = new PostgreSQLContainer<>(DockerImageName.parse("postgres:16-alpine"))
                .withDatabaseName("tomato_mig")
                .withUsername("tomato")
                .withPassword("tomato_mig")) {
            pg.start();

            var start = new CountDownLatch(1);
            try (var exec = Executors.newVirtualThreadPerTaskExecutor()) {
                Future<Integer> f1 = exec.submit(() -> {
                    start.await();
                    return Flyway.configure()
                            .dataSource(pg.getJdbcUrl(), pg.getUsername(), pg.getPassword())
                            .locations("classpath:db/migration")
                            .load()
                            .migrate()
                            .migrationsExecuted;
                });
                Future<Integer> f2 = exec.submit(() -> {
                    start.await();
                    return Flyway.configure()
                            .dataSource(pg.getJdbcUrl(), pg.getUsername(), pg.getPassword())
                            .locations("classpath:db/migration")
                            .load()
                            .migrate()
                            .migrationsExecuted;
                });
                start.countDown();
                // Exactly one instance executed V1 + V2 + V3 + V4 (4 migrations); the other waited on Flyway's advisory lock and executed 0.
                assertThat(f1.get() + f2.get()).isEqualTo(4);
            }
        }
    }
}
