package com.guardianservices.payments.ledger.support;

import java.nio.file.Path;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.utility.MountableFile;

/**
 * One Postgres per test JVM, initialised with the real {@code infra/postgres/init.sql} and accessed as the
 * non-superuser {@code ledger_svc} (Flyway runs as {@code ledger_owner}): privilege checks (append-only journal) are only meaningful for a
 * non-superuser, exactly like production.
 */
public final class TestDatabase {

    private static final PostgreSQLContainer<?> PG = new PostgreSQLContainer<>("postgres:16-alpine")
            .withCopyFileToContainer(MountableFile.forHostPath(Path.of("../infra/postgres/init.sql")),
                    "/docker-entrypoint-initdb.d/10-init.sql");

    static {
        PG.start();
    }

    private TestDatabase() {
    }

    /** JDBC URL of another database in the same container (for tests that need a fresh, un-migrated schema). */
    public static String url(String database) {
        return "jdbc:postgresql://" + PG.getHost() + ":" + PG.getMappedPort(5432) + "/" + database;
    }

    /** The container's superuser, for creating scratch databases. */
    public static org.springframework.jdbc.core.JdbcTemplate superuser() {
        return new org.springframework.jdbc.core.JdbcTemplate(new org.springframework.jdbc.datasource.DriverManagerDataSource(
                url(PG.getDatabaseName()), PG.getUsername(), PG.getPassword()));
    }

    public static void register(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url",
                () -> "jdbc:postgresql://" + PG.getHost() + ":" + PG.getMappedPort(5432) + "/ledger_db");
        // ledger_svc has CONNECTION LIMIT 30 (init.sql) and a JVM caches one Spring context per distinct test
        // configuration, so keep each context's pool small or the Nth cached context cannot connect
        registry.add("spring.datasource.hikari.maximum-pool-size", () -> "4");
        registry.add("spring.datasource.hikari.minimum-idle", () -> "1");
        registry.add("spring.datasource.username", () -> "ledger_svc");
        registry.add("spring.datasource.password", () -> "ledger_dev");
        registry.add("spring.flyway.user", () -> "ledger_owner");
        registry.add("spring.flyway.password", () -> "ledger_owner_dev");
    }
}
