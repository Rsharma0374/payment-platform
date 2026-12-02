package com.guardianservices.payments.ledger.account.dto;

import com.guardianservices.payments.ledger.account.AccountType;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

public record CreateAccountRequest(
        @NotBlank @Pattern(regexp = "^ACC-\\d{4,12}$") String accountId,
        @NotBlank @Size(max = 100) String ownerRef,
        @NotBlank @Pattern(regexp = "^[A-Z]{3}$") String currency,
        @NotNull AccountType type) {
}
