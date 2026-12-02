package com.guardianservices.payments.common.migration;

import javax.sql.DataSource;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.jdbc.DataSourceAutoConfiguration;
import org.springframework.context.annotation.Bean;

/** Enabled by {@code payments.schema.require-current=true} (the prod profiles), never in migration mode. */
@AutoConfiguration(after = DataSourceAutoConfiguration.class)
@ConditionalOnClass(name = "org.flywaydb.core.Flyway")
@ConditionalOnBean(DataSource.class)
@ConditionalOnProperty(name = "payments.schema.require-current", havingValue = "true")
public class SchemaVersionAutoConfiguration {

    @Bean
    public SchemaVersionGuard schemaVersionGuard(DataSource dataSource) {
        return new SchemaVersionGuard(dataSource);
    }
}
