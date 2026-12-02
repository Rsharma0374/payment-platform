package com.guardianservices.payments.common.migration;

import java.util.Arrays;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.MigrationInfo;
import org.flywaydb.core.api.MigrationInfoService;
import org.flywaydb.core.api.MigrationState;
import org.springframework.beans.factory.InitializingBean;

/**
 * In production the service does not migrate (SEC-15); this refuses to start it against a schema that is behind its code,
 * so "deployed but forgot to migrate" fails loudly at startup instead of as SQL errors later. It only READS the Flyway
 * history, with the runtime role (which has SELECT on it and nothing more).
 */
public class SchemaVersionGuard implements InitializingBean {

    private final DataSource dataSource;
    private final String[] locations;

    public SchemaVersionGuard(DataSource dataSource, String... locations) {
        this.dataSource = dataSource;
        this.locations = locations.length == 0 ? new String[] {"classpath:db/migration"} : locations;
    }

    @Override
    public void afterPropertiesSet() {
        MigrationInfoService info = Flyway.configure().dataSource(dataSource).locations(locations).load().info();
        MigrationInfo[] pending = info.pending();
        MigrationInfo[] failed = Arrays.stream(info.all()).filter(m -> m.getState() == MigrationState.FAILED)
                .toArray(MigrationInfo[]::new);
        if (pending.length > 0 || failed.length > 0) {
            String versions = Arrays.stream(pending.length > 0 ? pending : failed)
                    .map(m -> String.valueOf(m.getVersion())).reduce((a, b) -> a + ", " + b).orElse("");
            throw new IllegalStateException("The database schema is not current (" + (pending.length > 0 ? "pending" : "failed")
                    + " migration(s): " + versions + "). Run this jar with --spring.profiles.active=prod,migrate first.");
        }
    }
}
