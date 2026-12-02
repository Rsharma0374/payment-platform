package com.guardianservices.payments.fraud.rules;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.function.Predicate;
import org.junit.jupiter.api.Test;

class RuleEngineTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final ScreeningContext CTX =
            new ScreeningContext("T1", "ACC-1001", "ACC-2002", null, 500, "INR", "maker1", Instant.now());

    /** An evaluator that fires when the predicate says so and records the order rules were asked in. */
    private static RuleEvaluator evaluator(String type, Predicate<ScreeningContext> fires, List<String> asked) {
        return new RuleEvaluator() {
            @Override
            public String type() {
                return type;
            }

            @Override
            public Optional<String> evaluate(RuleDef rule, ScreeningContext ctx) {
                asked.add(type);
                return fires.test(ctx) ? Optional.of(type + " fired") : Optional.empty();
            }
        };
    }

    private static RuleDef def(String type, Action action, boolean enabled, int priority) {
        return new RuleDef(type, JSON.createObjectNode(), action, enabled, priority, 0);
    }

    private Screening run(List<RuleDef> rules, RuleEvaluator... evaluators) {
        RuleRepository repo = mock(RuleRepository.class);
        when(repo.findAllOrdered()).thenReturn(rules);
        return new RuleEngine(repo, List.of(evaluators)).evaluate(CTX);
    }

    @Test
    void noRuleFiringMeansApproved() {
        List<String> asked = new ArrayList<>();
        Screening s = run(List.of(def("A", Action.HOLD, true, 1)), evaluator("A", c -> false, asked));
        assertThat(s.verdict()).isEqualTo(Screening.Verdict.APPROVED);
        assertThat(s.hits()).isEmpty();
        assertThat(s.decidingHit()).isNull();
    }

    @Test
    void aFiredHoldRuleHolds() {
        Screening s = run(List.of(def("A", Action.HOLD, true, 1)), evaluator("A", c -> true, new ArrayList<>()));
        assertThat(s.verdict()).isEqualTo(Screening.Verdict.HELD);
        assertThat(s.decidingHit().type()).isEqualTo("A");
    }

    @Test
    void rulesAreAskedInTheOrderTheyAreGivenAndEveryEnabledRuleIsEvaluated() {
        List<String> asked = new ArrayList<>();
        run(List.of(def("S", Action.REJECT, true, 10), def("V", Action.HOLD, true, 20), def("X", Action.HOLD, true, 30)),
                evaluator("S", c -> true, asked), evaluator("V", c -> true, asked), evaluator("X", c -> false, asked));
        assertThat(asked).containsExactly("S", "V", "X");                            // no short-circuit: full record
    }

    @Test
    void aRejectWinsOverAnEarlierHoldRegardlessOfPriority() {
        Screening s = run(List.of(def("H", Action.HOLD, true, 1), def("R", Action.REJECT, true, 99)),
                evaluator("H", c -> true, new ArrayList<>()), evaluator("R", c -> true, new ArrayList<>()));
        assertThat(s.verdict()).isEqualTo(Screening.Verdict.REJECTED);
        assertThat(s.decidingHit().type()).isEqualTo("R");
        assertThat(s.hits()).extracting(Hit::type).containsExactly("H", "R");        // both are on the record
    }

    @Test
    void theFirstRejectByPriorityIsTheDecidingOne() {
        Screening s = run(List.of(def("R1", Action.REJECT, true, 1), def("R2", Action.REJECT, true, 2)),
                evaluator("R1", c -> true, new ArrayList<>()), evaluator("R2", c -> true, new ArrayList<>()));
        assertThat(s.decidingHit().type()).isEqualTo("R1");
    }

    @Test
    void disabledRulesAreSkippedAndAnApproveActionNeverHolds() {
        List<String> asked = new ArrayList<>();
        Screening s = run(List.of(def("OFF", Action.REJECT, false, 1), def("OK", Action.APPROVE, true, 2)),
                evaluator("OFF", c -> true, asked), evaluator("OK", c -> true, asked));
        assertThat(asked).containsExactly("OK");
        assertThat(s.verdict()).isEqualTo(Screening.Verdict.APPROVED);
        assertThat(s.hits()).extracting(Hit::type).containsExactly("OK");
    }

    @Test
    void aRuleWithNoEvaluatorIsSkippedNotFatal() {
        Screening s = run(List.of(def("GHOST", Action.REJECT, true, 1)));
        assertThat(s.verdict()).isEqualTo(Screening.Verdict.APPROVED);
    }

    @Test
    void anEvaluatorFailurePropagatesSoTheTransferIsNeverApprovedByAccident() {
        RuleEvaluator broken = new RuleEvaluator() {
            @Override
            public String type() {
                return "B";
            }

            @Override
            public Optional<String> evaluate(RuleDef rule, ScreeningContext ctx) {
                throw new DependencyUnavailableException("store down");
            }
        };
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> run(List.of(def("B", Action.HOLD, true, 1)), broken))
                .isInstanceOf(DependencyUnavailableException.class);
    }
}
