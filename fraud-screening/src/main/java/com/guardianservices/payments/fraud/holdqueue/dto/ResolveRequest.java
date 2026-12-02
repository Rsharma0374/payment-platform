package com.guardianservices.payments.fraud.holdqueue.dto;

import jakarta.validation.constraints.Size;

/** Optional body for release / reject. */
public record ResolveRequest(@Size(max = 200) String reason) {
}
