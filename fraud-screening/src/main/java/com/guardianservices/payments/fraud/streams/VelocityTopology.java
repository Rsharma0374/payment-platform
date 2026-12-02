package com.guardianservices.payments.fraud.streams;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.guardianservices.payments.common.events.Topics;
import java.io.IOException;
import java.time.Duration;
import java.util.List;
import org.apache.kafka.common.serialization.Serdes;
import org.apache.kafka.streams.KeyValue;
import org.apache.kafka.streams.StreamsBuilder;
import org.apache.kafka.streams.Topology;
import org.apache.kafka.streams.kstream.Consumed;
import org.apache.kafka.streams.kstream.Grouped;
import org.apache.kafka.streams.kstream.Materialized;
import org.apache.kafka.streams.kstream.TimeWindows;
import org.apache.kafka.streams.state.Stores;

/**
 * Tumbling 60 s count of accepted transfers per debtor from {@code payments.transfer.events} (ARCHITECTURE section 9,
 * ADR-0008). Built by a pure function so it can be tested with {@code TopologyTestDriver}.
 */
public final class VelocityTopology {

    public static final String STORE = "velocity-1m";
    public static final Duration WINDOW = Duration.ofSeconds(60);
    private static final Duration RETENTION = Duration.ofHours(1);
    private static final ObjectMapper JSON = new ObjectMapper();

    private VelocityTopology() {
    }

    public static Topology build() {
        StreamsBuilder builder = new StreamsBuilder();
        builder.stream(Topics.TRANSFER_EVENTS, Consumed.with(Serdes.String(), Serdes.String()))
                .flatMap((key, value) -> debtorOf(value).map(d -> List.of(KeyValue.pair(d, "1"))).orElse(List.of()))
                .groupByKey(Grouped.with(Serdes.String(), Serdes.String()))
                .windowedBy(TimeWindows.ofSizeWithNoGrace(WINDOW))
                .count(Materialized.<String, Long>as(Stores.persistentWindowStore(STORE, RETENTION, WINDOW, false))
                        .withKeySerde(Serdes.String()).withValueSerde(Serdes.Long()));
        return builder.build();
    }

    /** The debtor of a TransferAccepted event; anything else (other event types, malformed JSON) is skipped. */
    static java.util.Optional<String> debtorOf(String value) {
        try {
            JsonNode event = JSON.readTree(value);
            if (!"TransferAccepted".equals(event.path("type").asText())) {
                return java.util.Optional.empty();
            }
            String debtor = event.path("payload").path("debtorAccount").asText("");
            return debtor.isBlank() ? java.util.Optional.empty() : java.util.Optional.of(debtor);
        } catch (IOException | RuntimeException e) {
            return java.util.Optional.empty();
        }
    }
}
