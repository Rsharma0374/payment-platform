package com.guardianservices.payments.fraud.streams;

import com.guardianservices.payments.fraud.rules.DependencyUnavailableException;
import com.guardianservices.payments.fraud.rules.VelocityCounter;
import java.time.Duration;
import java.time.Instant;
import java.util.Properties;
import lombok.extern.slf4j.Slf4j;
import org.apache.kafka.common.serialization.Serdes;
import org.apache.kafka.streams.KafkaStreams;
import org.apache.kafka.streams.StoreQueryParameters;
import org.apache.kafka.streams.StreamsConfig;
import org.apache.kafka.streams.errors.InvalidStateStoreException;
import org.apache.kafka.streams.state.QueryableStoreTypes;
import org.apache.kafka.streams.state.ReadOnlyWindowStore;
import org.apache.kafka.streams.state.WindowStoreIterator;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.SmartLifecycle;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** Runs the velocity topology and answers "how many transfers did this debtor have in the last 60 s". */
@Slf4j
@Component
@ConditionalOnProperty(name = "payments.fraud.streams.enabled", havingValue = "true", matchIfMissing = true)
public class StreamsVelocityCounter implements VelocityCounter, SmartLifecycle {

    private final String bootstrap;
    private final String stateDir;
    private volatile KafkaStreams streams;

    public StreamsVelocityCounter(@Value("${spring.kafka.bootstrap-servers}") String bootstrap,
                                  @Value("${payments.fraud.streams.state-dir}") String stateDir) {
        this.bootstrap = bootstrap;
        this.stateDir = stateDir;
    }

    @Override
    public synchronized void start() {
        Properties p = new Properties();
        p.put(StreamsConfig.APPLICATION_ID_CONFIG, "fraud-screening-velocity");
        p.put(StreamsConfig.BOOTSTRAP_SERVERS_CONFIG, bootstrap);
        p.put(StreamsConfig.DEFAULT_KEY_SERDE_CLASS_CONFIG, Serdes.StringSerde.class);
        p.put(StreamsConfig.DEFAULT_VALUE_SERDE_CLASS_CONFIG, Serdes.StringSerde.class);
        p.put(StreamsConfig.STATE_DIR_CONFIG, stateDir);
        p.put(StreamsConfig.STATESTORE_CACHE_MAX_BYTES_CONFIG, 0);       // counts visible as soon as they are processed
        p.put(StreamsConfig.COMMIT_INTERVAL_MS_CONFIG, 500);
        p.put(StreamsConfig.NUM_STREAM_THREADS_CONFIG, 1);
        p.put(StreamsConfig.REPLICATION_FACTOR_CONFIG, 1);
        p.put(StreamsConfig.consumerPrefix("auto.offset.reset"), "earliest");
        KafkaStreams s = new KafkaStreams(VelocityTopology.build(), p);
        s.setUncaughtExceptionHandler(e -> {
            log.error("Velocity stream thread failed, replacing it", e);
            return org.apache.kafka.streams.errors.StreamsUncaughtExceptionHandler.StreamThreadExceptionResponse
                    .REPLACE_THREAD;
        });
        s.start();
        this.streams = s;
        log.info("Velocity stream started (state dir {})", stateDir);
    }

    /** A Streams client that reached ERROR (e.g. its source topic did not exist yet) never recovers by itself. */
    static boolean needsRestart(KafkaStreams.State state) {
        return state == KafkaStreams.State.ERROR || state == KafkaStreams.State.NOT_RUNNING
                || state == KafkaStreams.State.PENDING_ERROR;
    }

    /** Self-healing: a dead stream is rebuilt, so the service recovers without an operator restarting it. */
    @Scheduled(fixedDelayString = "${payments.fraud.streams.health-check-interval:30s}")
    public synchronized void restartIfFailed() {
        KafkaStreams s = streams;
        if (s != null && needsRestart(s.state())) {
            log.warn("Velocity stream is {}; restarting it", s.state());
            stop();
            start();
        }
    }

    @Override
    public synchronized void stop() {
        KafkaStreams s = streams;
        if (s != null) {
            s.close(Duration.ofSeconds(10));
            streams = null;
        }
    }

    @Override
    public boolean isRunning() {
        return streams != null;
    }

    @Override
    public int recentCount(String debtorAccount, Instant now) {
        KafkaStreams s = streams;
        if (s == null || s.state() != KafkaStreams.State.RUNNING) {
            throw new DependencyUnavailableException("Velocity stream is not running (state "
                    + (s == null ? "stopped" : s.state()) + ")");
        }
        try {
            ReadOnlyWindowStore<String, Long> store = s.store(StoreQueryParameters.fromNameAndType(
                    VelocityTopology.STORE, QueryableStoreTypes.windowStore()));
            return maxCountInWindows(store, debtorAccount, now);
        } catch (InvalidStateStoreException e) {
            throw new DependencyUnavailableException("Velocity store not ready: " + e.getMessage(), e);
        }
    }

    /**
     * The busiest tumbling window that overlaps the trailing 60 s (start within the last 120 s). A burst straddling
     * a window boundary is split between two windows, and a window that ended seconds ago still describes activity
     * inside the trailing minute; comparing the busiest overlapping window is the closest a tumbling window gets to
     * "per 60 s". It errs on the side of holding, never of missing a burst.
     */
    public static int maxCountInWindows(ReadOnlyWindowStore<String, Long> store, String debtor, Instant now) {
        long max = 0;
        Instant from = now.minus(VelocityTopology.WINDOW.multipliedBy(2)).plusMillis(1);
        try (WindowStoreIterator<Long> it = store.fetch(debtor, from, now)) {
            while (it.hasNext()) {
                max = Math.max(max, it.next().value);
            }
        }
        return (int) Math.min(max, Integer.MAX_VALUE);
    }
}
