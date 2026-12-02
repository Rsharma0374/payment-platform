package com.guardianservices.payments.fraud.rules;

import java.util.Optional;
import org.springframework.stereotype.Component;

/** VELOCITY_AMOUNT: cumulative amount from one debtor in 24 h above the limit (default INR 5,00,000). */
@Component
public class VelocityAmountRule implements RuleEvaluator {

    public static final String TYPE = "VELOCITY_AMOUNT";

    private final CumulativeAmounts amounts;

    public VelocityAmountRule(CumulativeAmounts amounts) {
        this.amounts = amounts;
    }

    @Override
    public String type() {
        return TYPE;
    }

    @Override
    public Optional<String> evaluate(RuleDef rule, ScreeningContext ctx) {
        long max = rule.params().get("maxAmountMinor").asLong();
        long total = amounts.total(ctx.debtorAccount(), ctx.now());
        return total > max ? Optional.of("24h total " + total + " > " + max) : Optional.empty();
    }
}
