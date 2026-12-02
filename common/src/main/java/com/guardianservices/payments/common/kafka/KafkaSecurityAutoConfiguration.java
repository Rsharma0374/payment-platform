package com.guardianservices.payments.common.kafka;

import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.kafka.KafkaAutoConfiguration;
import org.springframework.boot.autoconfigure.kafka.KafkaProperties;
import org.springframework.context.annotation.Bean;

/** Active only when {@code payments-kafka-secure.yml} was imported (it sets {@code payments.kafka.secure-required}). */
@AutoConfiguration(after = KafkaAutoConfiguration.class)
@ConditionalOnProperty(name = "payments.kafka.secure-required", havingValue = "true")
public class KafkaSecurityAutoConfiguration {

    @Bean
    public KafkaSecurityGuard kafkaSecurityGuard(KafkaProperties kafka) {
        return new KafkaSecurityGuard(kafka);
    }
}
