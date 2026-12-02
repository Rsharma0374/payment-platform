package com.guardianservices.payments.api.transfer.dto;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

/** ISO 20022-aligned transfer instruction (README). */
public record TransferRequest(
        @NotBlank @Size(max = 35) @Pattern(regexp = "^[A-Za-z0-9._/-]+$") String endToEndId,
        @NotBlank @Pattern(regexp = "^ACC-\\d{4,12}$") String debtorAccount,
        @NotBlank @Pattern(regexp = "^ACC-\\d{4,12}$") String creditorAccount,
        @NotNull @Valid InstructedAmount instructedAmount,
        @Size(max = 140) String remittanceInfo) {
}
