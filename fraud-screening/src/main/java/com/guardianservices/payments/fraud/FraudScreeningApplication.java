package com.guardianservices.payments.fraud;

import com.guardianservices.payments.common.migration.SchemaMigration;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

@SpringBootApplication
public class FraudScreeningApplication {

    public static void main(String[] args) {
        if (SchemaMigration.requested(args)) {          // --spring.profiles.active=prod,migrate: migrate as the owner, then exit
            SchemaMigration.run(args);
            return;
        }
        SpringApplication.run(FraudScreeningApplication.class, args);
    }
}
