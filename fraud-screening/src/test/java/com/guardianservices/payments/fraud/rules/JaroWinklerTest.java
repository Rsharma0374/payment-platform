package com.guardianservices.payments.fraud.rules;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

import org.junit.jupiter.api.Test;

class JaroWinklerTest {

    @Test
    void matchesTheReferenceValuesFromTheLiterature() {
        assertThat(JaroWinkler.similarity("MARTHA", "MARHTA")).isCloseTo(0.9611, within(0.0005));
        assertThat(JaroWinkler.similarity("DWAYNE", "DUANE")).isCloseTo(0.84, within(0.005));
        assertThat(JaroWinkler.similarity("DIXON", "DICKSONX")).isCloseTo(0.8133, within(0.0005));
    }

    @Test
    void identicalIgnoringCaseSpacingAndPunctuationIsOne() {
        assertThat(JaroWinkler.similarity("Ivan Petrov", "ivan   petrov")).isEqualTo(1.0);
        assertThat(JaroWinkler.similarity("O'Brien, Sean", "o brien sean")).isEqualTo(1.0);
    }

    @Test
    void emptyAndDisjointInputs() {
        assertThat(JaroWinkler.similarity("", "")).isEqualTo(1.0);
        assertThat(JaroWinkler.similarity("abc", "")).isZero();
        assertThat(JaroWinkler.similarity(null, "abc")).isZero();
        assertThat(JaroWinkler.similarity("abc", "xyz")).isZero();
    }

    @Test
    void closeNamesClearTheThresholdAndDifferentNamesDoNot() {
        assertThat(JaroWinkler.similarity("Ivan Petrov", "Ivan Petrof")).isGreaterThanOrEqualTo(0.92);
        assertThat(JaroWinkler.similarity("Mohammed Al Rashid", "Mohamed Al Rashid")).isGreaterThanOrEqualTo(0.92);
        assertThat(JaroWinkler.similarity("Ivan Petrov", "Maria Garcia")).isLessThan(0.92);
    }

    @Test
    void whyAccountReferencesAreComparedExactlyNotFuzzily() {
        // neighbouring account ids score above the 0.92 threshold, so fuzzy matching them would flag innocent accounts
        assertThat(JaroWinkler.similarity("ACC-1001", "ACC-1002")).isGreaterThanOrEqualTo(0.92);
    }

    @Test
    void isSymmetricAndBounded() {
        String[] samples = {"alpha", "alphabet", "beta", "x", "Ivan Petrov", "Petrov Ivan"};
        for (String a : samples) {
            for (String b : samples) {
                double ab = JaroWinkler.similarity(a, b);
                assertThat(ab).isBetween(0.0, 1.0);
                assertThat(ab).isCloseTo(JaroWinkler.similarity(b, a), within(1e-9));
            }
        }
    }
}
