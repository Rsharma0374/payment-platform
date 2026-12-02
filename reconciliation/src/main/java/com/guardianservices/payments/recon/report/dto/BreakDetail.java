package com.guardianservices.payments.recon.report.dto;

import java.time.Instant;
import java.util.List;

public record BreakDetail(BreakResponse breakInfo, List<Event> history) {

    public record Event(String fromStatus, String toStatus, String actor, String note, Instant at) {
    }
}
