package com.guardianservices.payments.common.kafka;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.springframework.beans.factory.InitializingBean;
import org.springframework.boot.autoconfigure.kafka.KafkaProperties;

/**
 * Fails startup when the secure Kafka configuration ({@code payments-kafka-secure.yml}) was imported but not fully
 * provided. Spring leaves an unresolvable {@code ${KAFKA_PASSWORD}} as literal text, so without this check a missing
 * secret would not fail at startup: the service would come up and silently never authenticate. Only the NAMES of the
 * missing settings are reported, never values.
 */
public class KafkaSecurityGuard implements InitializingBean {

    private final KafkaProperties kafka;

    public KafkaSecurityGuard(KafkaProperties kafka) {
        this.kafka = kafka;
    }

    @Override
    public void afterPropertiesSet() {
        List<String> problems = new ArrayList<>();
        for (String server : kafka.getBootstrapServers()) {
            if (server.contains("${")) {
                problems.add("KAFKA_BOOTSTRAP_SERVERS");
            }
        }
        Map<String, String> props = kafka.getProperties();
        String jaas = props.get("sasl.jaas.config");
        if (jaas == null || jaas.contains("${")) {
            problems.add("KAFKA_USERNAME / KAFKA_PASSWORD");
        }
        String protocol = kafka.getSecurity().getProtocol();
        if (protocol == null || protocol.isBlank() || "PLAINTEXT".equalsIgnoreCase(protocol) || protocol.contains("${")) {
            problems.add("KAFKA_SECURITY_PROTOCOL (must be SASL_SSL, or SASL_PLAINTEXT on an isolated broker)");
        }
        if (!problems.isEmpty()) {
            throw new IllegalStateException("Secure Kafka is required but not configured; set: " + String.join(", ", problems));
        }
    }
}
