package com.guardianservices.payments.ledger.settlement.dto;

import java.time.LocalDate;
import java.util.List;

/** A page of postings; {@code nextAfterId} is the cursor for the next page, or null when this was the last. */
public record SettlementPage(LocalDate date, List<SettlementPosting> postings, Long nextAfterId) {
}
