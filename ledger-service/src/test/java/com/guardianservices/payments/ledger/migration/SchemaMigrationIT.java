package com.guardianservices.payments.ledger.migration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.guardianservices.payments.common.migration.SchemaMigration;
import com.guardianservices.payments.common.migration.SchemaVersionGuard;
import com.guardianservices.payments.ledger.support.TestDatabase;
import java.util.UUID;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

/**
 * SEC-15: in production the schema is migrated by a separate, short-lived process (the jar in the {@code migrate} profile)
 * holding the owner credentials, and the service itself refuses to start against a schema that is behind its code.
 */
class SchemaMigrationIT {

    /** A brand-new database owned by ledger_owner, which ledger_svc may connect to, exactly as init.sql sets up ledger_db. */
    private static String freshDatabase() {
        String db = "ledger_m_" + UUID.randomUUID().toString().replace("-", "").substring(0, 10);
        JdbcTemplate su = TestDatabase.superuser();
        su.execute("CREATE DATABASE " + db + " OWNER ledger_owner");
        su.execute("REVOKE CONNECT ON DATABASE " + db + " FROM PUBLIC");
        su.execute("GRANT CONNECT ON DATABASE " + db + " TO ledger_svc");
        return db;
    }

    private static DataSource runtime(String db) {
        return new DriverManagerDataSource(TestDatabase.url(db), "ledger_svc", "ledger_dev");
    }

    private static String[] migrateArgs(String db, String ownerPassword) {
        // exactly how the systemd unit starts it: prod + migrate profiles, everything else from the environment
        return new String[] {"--spring.profiles.active=prod,migrate", "--DB_URL=" + TestDatabase.url(db),
                "--DB_MIGRATION_USER=ledger_owner", "--DB_MIGRATION_PASSWORD=" + ownerPassword};
    }

    private static int migrationFiles() throws Exception {
        return new PathMatchingResourcePatternResolver().getResources("classpath:db/migration/V*.sql").length;
    }

    @Test
    void theMigrateProfileIsRecognisedHoweverItIsGiven() {
        assertThat(SchemaMigration.requested(new String[] {"--spring.profiles.active=prod,migrate"})).isTrue();
        assertThat(SchemaMigration.requested(new String[] {"--spring.profiles.active=prod"})).isFalse();
        assertThat(SchemaMigration.requested(new String[] {"--spring.profiles.active=prod,migrated"})).isFalse();
    }

    @Test
    void migrationModeAppliesEveryMigrationAsTheOwnerAndTheRuntimeRoleGetsOnlyItsGrants() throws Exception {
        String db = freshDatabase();
        SchemaMigration.run(migrateArgs(db, "ledger_owner_dev"));

        JdbcTemplate app = new JdbcTemplate(runtime(db));
        assertThat(app.queryForObject("SELECT count(*) FROM flyway_schema_history WHERE success", Integer.class))
                .isEqualTo(migrationFiles());
        assertThat(app.queryForObject("SELECT tableowner FROM pg_tables WHERE tablename = 'audit_log'", String.class))
                .isEqualTo("ledger_owner");
        // the runtime role can do its job and nothing more
        assertThat(app.queryForObject("SELECT count(*) FROM accounts", Integer.class)).isNotNull();
        assertThatThrownBy(() -> app.execute("DELETE FROM postings")).hasRootCauseMessage("ERROR: permission denied for table postings");
        assertThatThrownBy(() -> app.execute("INSERT INTO flyway_schema_history (installed_rank, description, type, script, "
                + "installed_by, execution_time, success) VALUES (999, 'x', 'SQL', 'x', 'x', 0, true)"))
                .hasRootCauseMessage("ERROR: permission denied for table flyway_schema_history");

        // and the service's own startup check is satisfied
        assertThatCode(() -> new SchemaVersionGuard(runtime(db)).afterPropertiesSet()).doesNotThrowAnyException();
        // running it again is a no-op
        assertThatCode(() -> SchemaMigration.run(migrateArgs(db, "ledger_owner_dev"))).doesNotThrowAnyException();
    }

    @Test
    void theServiceRefusesToStartAgainstASchemaThatWasNeverMigrated() {
        String db = freshDatabase();
        assertThatThrownBy(() -> new SchemaVersionGuard(runtime(db)).afterPropertiesSet())
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("pending")
                .hasMessageContaining("--spring.profiles.active=prod,migrate");
    }

    @Test
    void aWrongOwnerPasswordFailsTheMigrationSoTheDeploymentStops() {
        String db = freshDatabase();
        assertThatThrownBy(() -> SchemaMigration.run(migrateArgs(db, "wrong"))).hasStackTraceContaining("password authentication failed");
    }
}
