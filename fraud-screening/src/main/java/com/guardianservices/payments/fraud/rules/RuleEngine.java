package com.guardianservices.payments.fraud.rules;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

/**
 * Runs every enabled rule in priority order. The first REJECT wins; otherwise the strongest fired action decides
 * (HOLD beats APPROVE); with no hits the transfer is approved. All rules are evaluated so the decision record lists
 * every rule that fired, not just the one that decided.
 */
@Slf4j
@Component
public class RuleEngine {

    private final RuleRepository rules;
    private final Map<String, RuleEvaluator> evaluators;

    public RuleEngine(RuleRepository rules, List<RuleEvaluator> evaluators) {
        this.rules = rules;
        this.evaluators = evaluators.stream().collect(Collectors.toMap(RuleEvaluator::type, Function.identity()));
    }

    public Screening evaluate(ScreeningContext ctx) {
        List<Hit> hits = new ArrayList<>();
        for (RuleDef rule : rules.findAllOrdered()) {
            if (!rule.enabled()) {
                continue;
            }
            RuleEvaluator evaluator = evaluators.get(rule.type());
            if (evaluator == null) {
                log.warn("No evaluator for rule type {}; skipped", rule.type());
                continue;
            }
            evaluator.evaluate(rule, ctx).ifPresent(detail -> hits.add(new Hit(rule.type(), rule.action(), detail)));
        }
        Screening.Verdict verdict = hits.stream().anyMatch(h -> h.action() == Action.REJECT)
                ? Screening.Verdict.REJECTED
                : hits.stream().anyMatch(h -> h.action() == Action.HOLD) ? Screening.Verdict.HELD
                        : Screening.Verdict.APPROVED;
        return new Screening(verdict, List.copyOf(hits));
    }
}
