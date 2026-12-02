package com.guardianservices.payments.orchestrator.replies;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.guardianservices.payments.common.events.EventEnvelope;
import com.guardianservices.payments.common.events.ProducerPolicy;
import com.guardianservices.payments.common.events.Topics;
import com.guardianservices.payments.orchestrator.saga.SagaService;
import lombok.extern.slf4j.Slf4j;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.slf4j.MDC;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.kafka.support.Acknowledgment;
import org.springframework.stereotype.Component;

/**
 * Consumes {@code payments.transfer.events}; only {@code TransferAccepted} starts a saga (the orchestrator's own
 * TransferCompleted / TransferFailed on the same topic are acknowledged and skipped).
 */
@Slf4j
@Component
public class TransferEventListener {

    public static final String LISTENER_ID = "transfer-events";

    private final SagaService service;
    private final ObjectMapper mapper;

    public TransferEventListener(SagaService service, ObjectMapper mapper) {
        this.service = service;
        this.mapper = mapper;
    }

    @KafkaListener(id = LISTENER_ID, topics = Topics.TRANSFER_EVENTS, groupId = "orchestrator")
    public void onEvent(ConsumerRecord<String, String> record, Acknowledgment ack) throws JsonProcessingException {
        EventEnvelope event = mapper.readValue(record.value(), EventEnvelope.class);
        ProducerPolicy.check(record.topic(), event);     // second layer behind the broker ACLs (SEC-10)
        if ("TransferAccepted".equals(event.type())) {
            MDC.put("correlationId", String.valueOf(event.correlationId()));
            MDC.put("transferId", String.valueOf(event.transferId()));
            try {
                service.start(event);
            } finally {
                MDC.clear();
            }
        }
        ack.acknowledge();
    }
}
