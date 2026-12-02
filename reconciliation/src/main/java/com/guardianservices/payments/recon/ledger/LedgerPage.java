package com.guardianservices.payments.recon.ledger;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.guardianservices.payments.recon.matching.LedgerPosting;
import java.time.LocalDate;
import java.util.List;

@JsonIgnoreProperties(ignoreUnknown = true)
public record LedgerPage(LocalDate date, List<LedgerPosting> postings, Long nextAfterId) {
}
