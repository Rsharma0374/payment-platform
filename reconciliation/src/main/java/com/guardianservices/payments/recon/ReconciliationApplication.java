package com.guardianservices.payments.recon;

import com.guardianservices.payments.common.migration.SchemaMigration;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

@SpringBootApplication
public class ReconciliationApplication {

    public static void main(String[] args) {
        if (SchemaMigration.requested(args)) {          // --spring.profiles.active=prod,migrate: migrate as the owner, then exit
            SchemaMigration.run(args);
            return;
        }
        SpringApplication.run(ReconciliationApplication.class, args);
    }
}
