package com.guardianservices.payments.ledger.adjustment.dto;

import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

public record AdjustmentRequest(
        @NotBlank @Pattern(regexp = "^ACC-\\d{4,12}$") String debitAccount,
        @NotBlank @Pattern(regexp = "^ACC-\\d{4,12}$") String creditAccount,
        @Min(1) long amountMinor,
        @NotBlank @Pattern(regexp = "^[A-Z]{3}$") String currency,
        @NotBlank @Size(max = 200) String reason) {
}
