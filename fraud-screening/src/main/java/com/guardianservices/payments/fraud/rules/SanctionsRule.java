package com.guardianservices.payments.fraud.rules;

import java.util.Locale;
import java.util.Optional;
import org.springframework.stereotype.Component;

/**
 * SANCTIONS: the creditor matches an active sanctions-list entry. Account references are compared exactly
 * (fuzzy matching of ids like ACC-1001 / ACC-1002 would flag neighbours: their Jaro-Winkler score is 0.95), and a
 * creditor name, when the command carries one, is compared with Jaro-Winkler against the threshold (default 0.92).
 */
@Component
public class SanctionsRule implements RuleEvaluator {

    public static final String TYPE = "SANCTIONS";
    private static final double DEFAULT_THRESHOLD = 0.92;

    private final SanctionsRepository sanctions;

    public SanctionsRule(SanctionsRepository sanctions) {
        this.sanctions = sanctions;
    }

    @Override
    public String type() {
        return TYPE;
    }

    @Override
    public Optional<String> evaluate(RuleDef rule, ScreeningContext ctx) {
        double threshold = rule.params().path("threshold").asDouble(DEFAULT_THRESHOLD);
        String account = ctx.creditorAccount() == null ? "" : ctx.creditorAccount().trim().toUpperCase(Locale.ROOT);
        for (SanctionsRepository.Entry e : sanctions.findActive()) {
            if (e.accountRef() != null && !e.accountRef().isBlank()
                    && e.accountRef().trim().toUpperCase(Locale.ROOT).equals(account)) {
                return Optional.of("creditor account matches sanctions entry #" + e.id());
            }
            if (ctx.creditorName() != null && e.name() != null && !e.name().isBlank()
                    && JaroWinkler.similarity(ctx.creditorName(), e.name()) >= threshold) {
                return Optional.of("creditor name matches sanctions entry #" + e.id());
            }
        }
        return Optional.empty();
    }
}
