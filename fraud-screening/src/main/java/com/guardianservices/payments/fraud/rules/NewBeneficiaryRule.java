package com.guardianservices.payments.fraud.rules;

import java.util.Optional;
import org.springframework.stereotype.Component;

/** NEW_BENEFICIARY_HIGH_VALUE: first transfer from this debtor to this creditor and at/above the threshold. */
@Component
public class NewBeneficiaryRule implements RuleEvaluator {

    public static final String TYPE = "NEW_BENEFICIARY_HIGH_VALUE";

    private final BeneficiaryRepository beneficiaries;

    public NewBeneficiaryRule(BeneficiaryRepository beneficiaries) {
        this.beneficiaries = beneficiaries;
    }

    @Override
    public String type() {
        return TYPE;
    }

    @Override
    public Optional<String> evaluate(RuleDef rule, ScreeningContext ctx) {
        long threshold = rule.params().get("thresholdMinor").asLong();
        if (ctx.amountMinor() < threshold || beneficiaries.exists(ctx.debtorAccount(), ctx.creditorAccount())) {
            return Optional.empty();
        }
        return Optional.of("first transfer to " + ctx.creditorAccount() + " and " + ctx.amountMinor() + " >= "
                + threshold);
    }
}
