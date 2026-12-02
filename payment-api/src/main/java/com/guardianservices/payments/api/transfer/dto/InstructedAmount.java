package com.guardianservices.payments.api.transfer.dto;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;

/** Amount in minor units (paise, cents) plus ISO 4217 currency. No floating point anywhere. */
public record InstructedAmount(
        @Min(1) @Max(999_999_999_999_999L) long minorUnits,
        @NotBlank @Pattern(regexp = "^[A-Z]{3}$") String currency) {
}
