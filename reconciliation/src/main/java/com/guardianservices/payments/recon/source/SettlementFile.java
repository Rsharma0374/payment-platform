package com.guardianservices.payments.recon.source;

import java.time.LocalDate;

/** The day's settlement file with the SHA-256 of its bytes. */
public record SettlementFile(LocalDate date, String name, byte[] content, String sha256) {
}
