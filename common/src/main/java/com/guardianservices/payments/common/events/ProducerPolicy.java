package com.guardianservices.payments.common.events;

import java.util.Map;
import java.util.Set;

/**
 * Which service may claim to have produced a message on which topic (SECURITY A1: the {@code producer} claim is checked
 * against the topic's ACL). The broker ACLs (infra/kafka/acls.csv) stop a principal from writing a topic at all; this
 * check is the second layer on the consumer side: a message whose envelope names a producer that never writes that
 * topic is not processed, whatever path it took (a misconfigured ACL, a replay, a buggy producer). It is a
 * non-retryable failure, so the message goes to the DLQ instead of being retried or applied.
 *
 * <p>The claim lives in the envelope, so it is only as trustworthy as the principal that wrote it; that is why the
 * broker ACLs, and not this class, are the primary control.
 */
public final class ProducerPolicy {

    private static final Map<String, Set<String>> BY_TOPIC = Map.of(
            Topics.TRANSFER_EVENTS, Set.of("payment-api", "orchestrator"),
            Topics.SAGA_COMMANDS_LEDGER, Set.of("orchestrator"),
            Topics.SAGA_COMMANDS_FRAUD, Set.of("orchestrator"),
            Topics.SAGA_REPLIES, Set.of("ledger-service", "fraud-screening"),
            Topics.TRANSFER_STATUS, Set.of("orchestrator"));

    /** Some event types have exactly one legitimate producer even on a topic several services write. */
    private static final Map<String, Set<String>> BY_TYPE = Map.of("TransferAccepted", Set.of("payment-api"));

    private ProducerPolicy() {
    }

    /**
     * @throws IllegalArgumentException (non-retryable in the platform's error handler) if the envelope's producer may
     *                                  not write {@code topic}, or may not produce this event type
     */
    public static void check(String topic, EventEnvelope event) {
        Set<String> allowed = BY_TOPIC.get(topic);
        if (allowed == null) {
            return;                                   // not a topic with a producer policy
        }
        if (event.producer() == null || !allowed.contains(event.producer())) {
            throw new IllegalArgumentException("Producer '" + safe(event.producer()) + "' may not write " + topic);
        }
        Set<String> typeProducers = BY_TYPE.get(event.type());
        if (typeProducers != null && !typeProducers.contains(event.producer())) {
            throw new IllegalArgumentException("Producer '" + safe(event.producer()) + "' may not produce "
                    + safe(event.type()));
        }
    }

    /** The claim is attacker-controlled text that ends up in logs: keep it short and printable. */
    private static String safe(String s) {
        if (s == null) {
            return "null";
        }
        String t = s.length() > 40 ? s.substring(0, 40) : s;
        return t.replaceAll("[^A-Za-z0-9._-]", "?");
    }
}
