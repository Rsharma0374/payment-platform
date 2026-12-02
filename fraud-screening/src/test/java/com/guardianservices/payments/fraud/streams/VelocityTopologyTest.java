package com.guardianservices.payments.fraud.streams;

import static org.assertj.core.api.Assertions.assertThat;

import com.guardianservices.payments.common.events.Topics;
import java.nio.file.Files;
import java.time.Instant;
import java.util.Properties;
import org.apache.kafka.common.serialization.Serdes;
import org.apache.kafka.common.serialization.StringSerializer;
import org.apache.kafka.streams.StreamsConfig;
import org.apache.kafka.streams.TestInputTopic;
import org.apache.kafka.streams.TopologyTestDriver;
import org.apache.kafka.streams.state.WindowStore;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** The 60 s tumbling-window velocity count, driven with explicit event times (no broker). */
class VelocityTopologyTest {

    /** A multiple of 60 000 ms, so window boundaries are easy to reason about. */
    private static final long T0 = 1_700_000_040_000L;

    private TopologyTestDriver driver;
    private TestInputTopic<String, String> input;
    private WindowStore<String, Long> store;

    @BeforeEach
    void setUp() throws Exception {
        Properties p = new Properties();
        p.put(StreamsConfig.APPLICATION_ID_CONFIG, "velocity-test");
        p.put(StreamsConfig.BOOTSTRAP_SERVERS_CONFIG, "dummy:9092");
        p.put(StreamsConfig.DEFAULT_KEY_SERDE_CLASS_CONFIG, Serdes.StringSerde.class);
        p.put(StreamsConfig.DEFAULT_VALUE_SERDE_CLASS_CONFIG, Serdes.StringSerde.class);
        p.put(StreamsConfig.STATE_DIR_CONFIG, Files.createTempDirectory("velocity-test").toString());
        driver = new TopologyTestDriver(VelocityTopology.build(), p);
        input = driver.createInputTopic(Topics.TRANSFER_EVENTS, new StringSerializer(), new StringSerializer());
        store = driver.getWindowStore(VelocityTopology.STORE);
    }

    @AfterEach
    void tearDown() {
        driver.close();
    }

    private static String accepted(String debtor) {
        return "{\"eventId\":\"e\",\"type\":\"TransferAccepted\",\"payload\":{\"debtorAccount\":\"" + debtor
                + "\",\"amountMinor\":100}}";
    }

    private void send(String debtor, long atMillis) {
        input.pipeInput("T-" + atMillis, accepted(debtor), Instant.ofEpochMilli(atMillis));
    }

    private int count(String debtor, long nowMillis) {
        return StreamsVelocityCounter.maxCountInWindows(store, debtor, Instant.ofEpochMilli(nowMillis));
    }

    @Test
    void countsTransfersPerDebtorWithinOneWindow() {
        for (int i = 0; i < 7; i++) {
            send("ACC-1001", T0 + i * 5_000L);          // 7 transfers in 30 s
        }
        send("ACC-2002", T0 + 1_000L);
        send("ACC-2002", T0 + 2_000L);

        assertThat(count("ACC-1001", T0 + 40_000L)).isEqualTo(7);
        assertThat(count("ACC-2002", T0 + 40_000L)).isEqualTo(2);
        assertThat(count("ACC-9999", T0 + 40_000L)).isZero();
    }

    @Test
    void transfersInTheNextWindowAreCountedSeparately() {
        for (int i = 0; i < 4; i++) {
            send("ACC-1001", T0 + 10_000L + i);          // window 1: four
        }
        for (int i = 0; i < 3; i++) {
            send("ACC-1001", T0 + 60_000L + 5_000L + i); // window 2: three
        }
        // the busiest window overlapping the trailing minute decides: a burst split by a boundary is not summed
        assertThat(count("ACC-1001", T0 + 70_000L)).isEqualTo(4);
        assertThat(store.fetch("ACC-1001", Instant.ofEpochMilli(T0), Instant.ofEpochMilli(T0 + 60_000L)).hasNext())
                .isTrue();
    }

    @Test
    void theWindowEdgeIsExactlySixtySeconds() {
        send("ACC-1001", T0 + 59_999L);                  // last millisecond of window 1
        send("ACC-1001", T0 + 60_000L);                  // first millisecond of window 2
        var it = store.fetch("ACC-1001", Instant.ofEpochMilli(T0), Instant.ofEpochMilli(T0 + 60_000L));
        long windows = 0;
        while (it.hasNext()) {
            assertThat(it.next().value).isEqualTo(1L);
            windows++;
        }
        it.close();
        assertThat(windows).isEqualTo(2);
    }

    @Test
    void activityOlderThanTheTrailingMinuteStopsCounting() {
        for (int i = 0; i < 6; i++) {
            send("ACC-1001", T0 + i);
        }
        assertThat(count("ACC-1001", T0 + 100_000L)).isEqualTo(6);     // the window still overlaps the last minute
        assertThat(count("ACC-1001", T0 + 130_000L)).isZero();         // two windows later it does not
    }

    @Test
    void onlyTransferAcceptedEventsAreCounted() {
        input.pipeInput("k", "{\"type\":\"TransferCompleted\",\"payload\":{\"debtorAccount\":\"ACC-1001\"}}",
                Instant.ofEpochMilli(T0));
        input.pipeInput("k", "{\"type\":\"TransferFailed\",\"payload\":{\"debtorAccount\":\"ACC-1001\"}}",
                Instant.ofEpochMilli(T0));
        send("ACC-1001", T0 + 1);
        assertThat(count("ACC-1001", T0 + 10_000L)).isEqualTo(1);
    }

    @Test
    void malformedOrIncompleteEventsAreSkippedWithoutBreakingTheStream() {
        input.pipeInput("k", "this is not json", Instant.ofEpochMilli(T0));
        input.pipeInput("k", "{\"type\":\"TransferAccepted\"}", Instant.ofEpochMilli(T0));
        input.pipeInput("k", "{\"type\":\"TransferAccepted\",\"payload\":{\"debtorAccount\":\"\"}}",
                Instant.ofEpochMilli(T0));
        input.pipeInput("k", "{\"type\":\"TransferAccepted\",\"payload\":{\"debtorAccount\":null}}",
                Instant.ofEpochMilli(T0));
        send("ACC-1001", T0 + 5);                         // the stream carries on
        assertThat(count("ACC-1001", T0 + 10_000L)).isEqualTo(1);
    }

    @Test
    void debtorExtractionHandlesEveryShape() {
        assertThat(VelocityTopology.debtorOf(accepted("ACC-1001"))).contains("ACC-1001");
        assertThat(VelocityTopology.debtorOf("{}")).isEmpty();
        assertThat(VelocityTopology.debtorOf("")).isEmpty();
        assertThat(VelocityTopology.debtorOf("[1,2]")).isEmpty();
    }

    @Test
    void aFailedStreamIsRestartedButARunningOrStartingOneIsLeftAlone() {
        for (var dead : new org.apache.kafka.streams.KafkaStreams.State[] {
                org.apache.kafka.streams.KafkaStreams.State.ERROR,
                org.apache.kafka.streams.KafkaStreams.State.NOT_RUNNING,
                org.apache.kafka.streams.KafkaStreams.State.PENDING_ERROR}) {
            assertThat(StreamsVelocityCounter.needsRestart(dead)).as(dead.name()).isTrue();
        }
        for (var alive : new org.apache.kafka.streams.KafkaStreams.State[] {
                org.apache.kafka.streams.KafkaStreams.State.RUNNING,
                org.apache.kafka.streams.KafkaStreams.State.REBALANCING,
                org.apache.kafka.streams.KafkaStreams.State.CREATED,
                org.apache.kafka.streams.KafkaStreams.State.PENDING_SHUTDOWN}) {
            assertThat(StreamsVelocityCounter.needsRestart(alive)).as(alive.name()).isFalse();
        }
    }
}
