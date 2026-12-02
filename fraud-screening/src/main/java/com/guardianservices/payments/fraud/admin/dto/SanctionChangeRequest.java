package com.guardianservices.payments.fraud.admin.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

/** ADD an entry (name and/or accountRef) or REMOVE one by id (soft: it is deactivated, history is kept). */
public record SanctionChangeRequest(
        @NotNull Operation operation,
        @Size(max = 200) String name,
        @Pattern(regexp = "^ACC-\\d{4,12}$") String accountRef,
        Long id,
        @NotBlank @Size(max = 200) String reason) {

    public enum Operation { ADD, REMOVE }
}
