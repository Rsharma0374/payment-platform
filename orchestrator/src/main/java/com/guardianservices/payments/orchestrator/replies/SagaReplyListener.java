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

/** Consumes {@code payments.saga.replies}; acks only after the saga transition has committed. */
@Slf4j
@Component
public class SagaReplyListener {

    public static final String LISTENER_ID = "saga-replies";

    private final SagaService service;
    private final ObjectMapper mapper;

    public SagaReplyListener(SagaService service, ObjectMapper mapper) {
        this.service = service;
        this.mapper = mapper;
    }

    @KafkaListener(id = LISTENER_ID, topics = Topics.SAGA_REPLIES, groupId = "orchestrator-replies")
    public void onReply(ConsumerRecord<String, String> record, Acknowledgment ack) throws JsonProcessingException {
        EventEnvelope reply = mapper.readValue(record.value(), EventEnvelope.class);
        ProducerPolicy.check(record.topic(), reply);     // second layer behind the broker ACLs (SEC-10)
        MDC.put("correlationId", String.valueOf(reply.correlationId()));
        MDC.put("transferId", String.valueOf(reply.transferId()));
        MDC.put("sagaId", String.valueOf(reply.sagaId()));
        try {
            service.onReply(reply);
            ack.acknowledge();
        } finally {
            MDC.clear();
        }
    }
}
