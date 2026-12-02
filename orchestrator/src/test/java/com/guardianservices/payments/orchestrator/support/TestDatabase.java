package com.guardianservices.payments.orchestrator.support;

import java.nio.file.Path;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.utility.MountableFile;

/** One Postgres per test JVM, initialised from the real infra/postgres/init.sql and used as {@code saga_svc}. */
public final class TestDatabase {

    private static final PostgreSQLContainer<?> PG = new PostgreSQLContainer<>("postgres:16-alpine")
            .withCopyFileToContainer(MountableFile.forHostPath(Path.of("../infra/postgres/init.sql")),
                    "/docker-entrypoint-initdb.d/10-init.sql");

    static {
        PG.start();
    }

    private TestDatabase() {
    }

    /** A connection as the schema OWNER, for tests that need DDL the runtime role (rightly) cannot run. */
    public static org.springframework.jdbc.core.JdbcTemplate ownerJdbc() {
        return new org.springframework.jdbc.core.JdbcTemplate(new org.springframework.jdbc.datasource.DriverManagerDataSource(
                "jdbc:postgresql://" + PG.getHost() + ":" + PG.getMappedPort(5432) + "/saga_db", "saga_owner", "saga_owner_dev"));
    }

    public static void register(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url",
                () -> "jdbc:postgresql://" + PG.getHost() + ":" + PG.getMappedPort(5432) + "/saga_db");
        // saga_svc has CONNECTION LIMIT 30 (init.sql); a JVM caches one Spring context per distinct test configuration
        registry.add("spring.datasource.hikari.maximum-pool-size", () -> "4");
        registry.add("spring.datasource.hikari.minimum-idle", () -> "1");
        registry.add("spring.datasource.username", () -> "saga_svc");
        registry.add("spring.datasource.password", () -> "saga_dev");
        // Flyway runs as the schema owner (saga_owner); the app connects as the restricted role (saga_svc) (ADR-0018)
        registry.add("spring.flyway.user", () -> "saga_owner");
        registry.add("spring.flyway.password", () -> "saga_owner_dev");
    }
}
