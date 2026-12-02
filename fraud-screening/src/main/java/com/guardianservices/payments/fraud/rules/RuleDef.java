package com.guardianservices.payments.fraud.rules;

import com.fasterxml.jackson.databind.JsonNode;

/** One row of {@code fraud_db.rules}. Lower {@code priority} is evaluated first. */
public record RuleDef(String type, JsonNode params, Action action, boolean enabled, int priority, long version) {
}
