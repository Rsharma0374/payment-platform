package com.guardianservices.payments.fraud.screening;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.guardianservices.payments.common.events.EventEnvelope;
import com.guardianservices.payments.common.events.ProducerPolicy;
import com.guardianservices.payments.common.events.Topics;
import lombok.extern.slf4j.Slf4j;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.slf4j.MDC;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.kafka.support.Acknowledgment;
import org.springframework.stereotype.Component;

/** Consumes {@code payments.saga.commands.fraud}; acks only after the decision transaction has committed. */
@Slf4j
@Component
public class ScreeningCommandListener {

    private final FraudScreeningService service;
    private final ObjectMapper mapper;

    public ScreeningCommandListener(FraudScreeningService service, ObjectMapper mapper) {
        this.service = service;
        this.mapper = mapper;
    }

    @KafkaListener(topics = Topics.SAGA_COMMANDS_FRAUD, groupId = "fraud-screening")
    public void onCommand(ConsumerRecord<String, String> record, Acknowledgment ack) throws JsonProcessingException {
        EventEnvelope cmd = mapper.readValue(record.value(), EventEnvelope.class);
        ProducerPolicy.check(record.topic(), cmd);     // second layer behind the broker ACLs (SEC-10)
        MDC.put("correlationId", String.valueOf(cmd.correlationId()));
        MDC.put("transferId", String.valueOf(cmd.transferId()));
        MDC.put("sagaId", String.valueOf(cmd.sagaId()));
        MDC.put("commandId", String.valueOf(cmd.eventId()));
        try {
            service.handle(cmd);
            ack.acknowledge();
        } finally {
            MDC.clear();
        }
    }
}
