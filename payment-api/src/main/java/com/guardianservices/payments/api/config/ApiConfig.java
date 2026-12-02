package com.guardianservices.payments.api.config;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Configuration;

@Configuration
@EnableConfigurationProperties({ApprovalProperties.class, IdempotencyProperties.class})
public class ApiConfig {
}
