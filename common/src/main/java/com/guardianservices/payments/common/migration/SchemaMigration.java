package com.guardianservices.payments.common.migration;

import java.util.Arrays;
import lombok.extern.slf4j.Slf4j;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.MigrationInfo;
import org.springframework.boot.Banner;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.autoconfigure.ImportAutoConfiguration;
import org.springframework.boot.autoconfigure.flyway.FlywayAutoConfiguration;
import org.springframework.boot.autoconfigure.jdbc.DataSourceAutoConfiguration;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Configuration;

/**
 * Migration mode (SEC-15, ADR-0019): the same jar, started with the {@code migrate} profile, applies the service's Flyway
 * migrations as the schema OWNER and exits. Nothing else starts: no web server, no Kafka, no schedulers, so the owner
 * credentials live only in this short-lived process. The long-running service runs with Flyway disabled and never sees them.
 *
 * <pre>java -jar ledger-service.jar --spring.profiles.active=prod,migrate</pre>
 */
@Slf4j
public final class SchemaMigration {

    private SchemaMigration() {
    }

    /** True when the {@code migrate} profile is requested on the command line, as a system property or in the environment. */
    public static boolean requested(String[] args) {
        String fromArgs = Arrays.stream(args).filter(a -> a.startsWith("--spring.profiles.active="))
                .map(a -> a.substring("--spring.profiles.active=".length())).findFirst().orElse(null);
        String value = fromArgs != null ? fromArgs
                : System.getProperty("spring.profiles.active", System.getenv("SPRING_PROFILES_ACTIVE"));
        return value != null && Arrays.stream(value.split(",")).map(String::trim).anyMatch("migrate"::equals);
    }

    /**
     * Migrates and returns normally on success; any failure (unreachable database, wrong owner password, a failing script)
     * propagates, so the process exits non-zero and the deployment stops before the new version starts.
     */
    public static void run(String[] args) {
        try (ConfigurableApplicationContext ctx = new SpringApplicationBuilder(MigrationOnly.class)
                .web(WebApplicationType.NONE).bannerMode(Banner.Mode.OFF).run(args)) {
            MigrationInfo current = ctx.getBean(Flyway.class).info().current();
            log.info("Schema migration finished; database is at version {}",
                    current == null ? "(empty)" : current.getVersion());
        }
    }

    /** Only a DataSource and Flyway: deliberately not a component scan of the service. */
    @Configuration(proxyBeanMethods = false)
    @ImportAutoConfiguration({DataSourceAutoConfiguration.class, FlywayAutoConfiguration.class})
    static class MigrationOnly {
    }
}
