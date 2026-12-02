package com.guardianservices.payments.fraud.admin.dto;

import com.fasterxml.jackson.databind.JsonNode;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

/** Proposed change to one existing rule. Omitted fields keep their current value. */
public record RuleChangeRequest(
        @NotBlank @Pattern(regexp = "^[A-Z_]{3,40}$") String ruleType,
        JsonNode params,
        @Pattern(regexp = "^(APPROVE|HOLD|REJECT)$") String action,
        Boolean enabled,
        @Min(1) @Max(1000) Integer priority,
        @NotBlank @Size(max = 200) String reason) {
}
