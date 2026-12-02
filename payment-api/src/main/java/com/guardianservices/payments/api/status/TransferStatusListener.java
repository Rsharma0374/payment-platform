package com.guardianservices.payments.api.status;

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

/** Consumes {@code payments.transfer.status}; acks only after the DB transaction has committed. */
@Slf4j
@Component
public class TransferStatusListener {

    private final StatusUpdateService service;
    private final ObjectMapper mapper;

    public TransferStatusListener(StatusUpdateService service, ObjectMapper mapper) {
        this.service = service;
        this.mapper = mapper;
    }

    @KafkaListener(topics = Topics.TRANSFER_STATUS, groupId = "payment-api")
    public void onStatus(ConsumerRecord<String, String> record, Acknowledgment ack) throws JsonProcessingException {
        EventEnvelope event = mapper.readValue(record.value(), EventEnvelope.class);
        ProducerPolicy.check(record.topic(), event);     // second layer behind the broker ACLs (SEC-10)
        MDC.put("correlationId", String.valueOf(event.correlationId()));
        MDC.put("transferId", String.valueOf(event.transferId()));
        MDC.put("sagaId", String.valueOf(event.sagaId()));
        try {
            service.apply(event);
            ack.acknowledge();
        } finally {
            MDC.clear();
        }
    }
}
