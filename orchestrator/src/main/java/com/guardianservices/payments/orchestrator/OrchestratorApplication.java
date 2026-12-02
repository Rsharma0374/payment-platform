package com.guardianservices.payments.orchestrator;

import com.guardianservices.payments.common.migration.SchemaMigration;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

@SpringBootApplication
public class OrchestratorApplication {

    public static void main(String[] args) {
        if (SchemaMigration.requested(args)) {          // --spring.profiles.active=prod,migrate: migrate as the owner, then exit
            SchemaMigration.run(args);
            return;
        }
        SpringApplication.run(OrchestratorApplication.class, args);
    }
}
