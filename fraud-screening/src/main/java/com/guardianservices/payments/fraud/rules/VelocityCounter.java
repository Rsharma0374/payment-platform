package com.guardianservices.payments.fraud.rules;

import java.time.Instant;

/** Number of transfers a debtor has had accepted in the current 60 s tumbling window (Kafka Streams state). */
public interface VelocityCounter {

    int recentCount(String debtorAccount, Instant now);
}
