package com.guardianservices.payments.common.dlq;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.guardianservices.payments.common.audit.AuditService;
import com.guardianservices.payments.common.outbox.OutboxWriter;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.boot.autoconfigure.kafka.KafkaAutoConfiguration;
import org.springframework.boot.autoconfigure.kafka.KafkaProperties;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.transaction.PlatformTransactionManager;

/** The DLQ inspection / replay API, enabled only for services that declare {@code payments.dlq.topics}. */
@AutoConfiguration(after = KafkaAutoConfiguration.class)
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@ConditionalOnProperty(prefix = "payments.dlq", name = "topics")
@EnableConfigurationProperties(DlqProperties.class)
public class DlqAutoConfiguration {

    @Bean
    @ConditionalOnBean(KafkaTemplate.class)
    public DlqService dlqService(DlqProperties props, KafkaProperties kafkaProperties,
            KafkaTemplate<String, String> kafka, ObjectMapper mapper, ObjectProvider<OutboxWriter> outbox,
            ObjectProvider<PlatformTransactionManager> txm, ObjectProvider<AuditService> chain) {
        return new DlqService(props, kafkaProperties, kafka, mapper, outbox, txm, chain);
    }

    @Bean
    @ConditionalOnBean(DlqService.class)
    public DlqController dlqController(DlqService service) {
        return new DlqController(service);
    }
}
