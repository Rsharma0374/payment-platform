package com.guardianservices.payments.common.dlq;

import java.util.List;

public record DlqStats(String sourceTopic, String dlqTopic, long messages, List<PartitionStats> partitions) {

    public record PartitionStats(int partition, long beginOffset, long endOffset) {
    }
}
