package com.guardianservices.payments.ledger.account.dto;

import java.time.LocalDate;
import java.util.List;

public record StatementResponse(String accountId, String currency, LocalDate from, LocalDate to,
                                List<StatementLine> lines) {
}
