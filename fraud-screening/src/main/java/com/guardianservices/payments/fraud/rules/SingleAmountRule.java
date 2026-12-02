package com.guardianservices.payments.fraud.rules;

import java.util.Optional;
import org.springframework.stereotype.Component;

/** SINGLE_AMOUNT: one transfer at or above the threshold (default INR 10,00,000). */
@Component
public class SingleAmountRule implements RuleEvaluator {

    public static final String TYPE = "SINGLE_AMOUNT";

    @Override
    public String type() {
        return TYPE;
    }

    @Override
    public Optional<String> evaluate(RuleDef rule, ScreeningContext ctx) {
        long threshold = rule.params().get("thresholdMinor").asLong();
        return ctx.amountMinor() >= threshold
                ? Optional.of("amount " + ctx.amountMinor() + " >= " + threshold) : Optional.empty();
    }
}
