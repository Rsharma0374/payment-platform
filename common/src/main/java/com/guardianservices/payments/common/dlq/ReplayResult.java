package com.guardianservices.payments.common.dlq;

import java.util.List;

public record ReplayResult(String sourceTopic, int partition, long fromOffset, int read, int replayed,
                           List<Rejected> rejected) {

    /** A dead letter that was NOT replayed because it failed schema re-validation. It stays in the DLQ. */
    public record Rejected(long offset, String reason) {
    }
}
