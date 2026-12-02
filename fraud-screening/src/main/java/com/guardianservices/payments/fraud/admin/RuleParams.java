package com.guardianservices.payments.fraud.admin;

import com.fasterxml.jackson.databind.JsonNode;
import com.guardianservices.payments.common.errors.ErrorCode;
import com.guardianservices.payments.common.errors.PaymentsException;
import java.util.Iterator;
import java.util.Map;
import java.util.Set;

/** Strict validation of rule parameters: known keys only, right types, sane ranges. */
public final class RuleParams {

    private record Spec(Set<String> keys) {
    }

    private static final Map<String, Spec> SPECS = Map.of(
            "VELOCITY_COUNT", new Spec(Set.of("maxCount")),
            "VELOCITY_AMOUNT", new Spec(Set.of("maxAmountMinor")),
            "SINGLE_AMOUNT", new Spec(Set.of("thresholdMinor")),
            "SANCTIONS", new Spec(Set.of("threshold")),
            "NEW_BENEFICIARY_HIGH_VALUE", new Spec(Set.of("thresholdMinor")));

    private RuleParams() {
    }

    public static boolean isKnown(String type) {
        return SPECS.containsKey(type);
    }

    public static void validate(String type, JsonNode params) {
        Spec spec = SPECS.get(type);
        if (spec == null) {
            throw new PaymentsException(ErrorCode.NOT_FOUND, "Unknown rule type");
        }
        if (params == null || !params.isObject()) {
            throw bad("params must be an object");
        }
        Iterator<String> names = params.fieldNames();
        while (names.hasNext()) {
            String name = names.next();
            if (!spec.keys().contains(name)) {
                throw bad("Unknown parameter '" + name + "' for " + type);
            }
        }
        for (String key : spec.keys()) {
            if (!params.has(key)) {
                throw bad("Missing parameter '" + key + "' for " + type);
            }
        }
        switch (type) {
            case "VELOCITY_COUNT" -> integer(params, "maxCount", 1, 10_000);
            case "VELOCITY_AMOUNT" -> integer(params, "maxAmountMinor", 1, Long.MAX_VALUE);
            case "SINGLE_AMOUNT", "NEW_BENEFICIARY_HIGH_VALUE" -> integer(params, "thresholdMinor", 1, Long.MAX_VALUE);
            case "SANCTIONS" -> {
                JsonNode t = params.get("threshold");
                if (!t.isNumber() || t.asDouble() < 0.5 || t.asDouble() > 1.0) {
                    throw bad("threshold must be a number between 0.5 and 1.0");
                }
            }
            default -> throw bad("Unsupported rule type");
        }
    }

    private static void integer(JsonNode params, String key, long min, long max) {
        JsonNode n = params.get(key);
        if (!n.isIntegralNumber() || n.asLong() < min || n.asLong() > max) {
            throw bad(key + " must be an integer between " + min + " and " + max);
        }
    }

    private static PaymentsException bad(String message) {
        return new PaymentsException(ErrorCode.VALIDATION_FAILED, message);
    }
}
