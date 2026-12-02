package com.guardianservices.payments.api.approval.dto;

import jakarta.validation.constraints.Size;

/** Optional body for approve/reject. */
public record DecisionRequest(@Size(max = 200) String reason) {
}
