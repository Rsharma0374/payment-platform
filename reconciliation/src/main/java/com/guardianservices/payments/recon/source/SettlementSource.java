package com.guardianservices.payments.recon.source;

import java.time.LocalDate;
import java.util.Optional;

/** Where settlement files come from: {@code infra/settlement/} or S3 (SECURITY A1: one file per date). */
public interface SettlementSource {

    /**
     * @return the file for the date, or empty when there is none
     * @throws SettlementInputException if it is oversized or fails its checksum manifest
     */
    Optional<SettlementFile> load(LocalDate date);
}
