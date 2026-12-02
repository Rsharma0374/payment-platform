package com.guardianservices.payments.recon.report.dto;

import jakarta.validation.constraints.NotNull;
import java.time.LocalDate;

/** @param acceptChangedFile accept a settlement file whose checksum differs from the one already reconciled */
public record RunRequest(@NotNull LocalDate businessDate, Boolean acceptChangedFile) {
}
