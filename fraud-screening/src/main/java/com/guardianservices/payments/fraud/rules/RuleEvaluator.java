package com.guardianservices.payments.fraud.rules;

import java.util.Optional;

/** The logic of one rule type. Stateless: everything it needs comes from the rule definition and the context. */
public interface RuleEvaluator {

    String type();

    /** @return why the rule fired, or empty if the transfer passes this rule */
    Optional<String> evaluate(RuleDef rule, ScreeningContext ctx);
}
