package com.guardianservices.payments.fraud.rules;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.guardianservices.payments.fraud.config.FraudProperties;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;

/** Each of the five default rules evaluated in isolation (ARCHITECTURE section 9). */
class RulesTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Instant NOW = Instant.parse("2026-11-13T10:00:00Z");

    private static RuleDef rule(String type, String params, Action action) {
        try {
            return new RuleDef(type, JSON.readTree(params), action, true, 10, 0);
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    private static ScreeningContext ctx(long amount) {
        return new ScreeningContext("T1", "ACC-1001", "ACC-2002", null, amount, "INR", "maker1", NOW);
    }

    private static ScreeningContext ctxWithName(String creditorAccount, String name) {
        return new ScreeningContext("T1", "ACC-1001", creditorAccount, name, 500, "INR", "maker1", NOW);
    }

    // ---- SINGLE_AMOUNT: >= INR 10,00,000

    @Test
    void singleAmountFiresAtAndAboveTheThresholdOnly() {
        SingleAmountRule r = new SingleAmountRule();
        RuleDef def = rule("SINGLE_AMOUNT", "{\"thresholdMinor\":100000000}", Action.HOLD);
        assertThat(r.evaluate(def, ctx(99_999_999))).isEmpty();
        assertThat(r.evaluate(def, ctx(100_000_000))).isPresent();               // "≥"
        assertThat(r.evaluate(def, ctx(250_000_000))).isPresent();
        assertThat(r.type()).isEqualTo("SINGLE_AMOUNT");
    }

    // ---- VELOCITY_COUNT: > 5 transfers in 60 s

    @Test
    void velocityCountFiresOnlyAboveTheMaximum() {
        VelocityCounter counter = mock(VelocityCounter.class);
        VelocityCountRule r = new VelocityCountRule(counter, new FraudProperties(new FraudProperties.Velocity(5)));
        RuleDef def = rule("VELOCITY_COUNT", "{\"maxCount\":5}", Action.HOLD);

        when(counter.recentCount("ACC-1001", NOW)).thenReturn(5);
        assertThat(r.evaluate(def, ctx(1))).isEmpty();                            // exactly 5 is allowed ("> 5")
        when(counter.recentCount("ACC-1001", NOW)).thenReturn(6);
        assertThat(r.evaluate(def, ctx(1))).isPresent();
    }

    @Test
    void velocityCountHonoursTheRuleParameterAndFallsBackToTheConfiguredDefault() {
        VelocityCounter counter = mock(VelocityCounter.class);
        when(counter.recentCount("ACC-1001", NOW)).thenReturn(3);
        VelocityCountRule strict = new VelocityCountRule(counter, new FraudProperties(new FraudProperties.Velocity(5)));
        assertThat(strict.evaluate(rule("VELOCITY_COUNT", "{\"maxCount\":2}", Action.HOLD), ctx(1))).isPresent();
        // no maxCount in the rule: payments.fraud.velocity.max-per-minute applies
        assertThat(strict.evaluate(rule("VELOCITY_COUNT", "{}", Action.HOLD), ctx(1))).isEmpty();
        VelocityCountRule tight = new VelocityCountRule(counter, new FraudProperties(new FraudProperties.Velocity(2)));
        assertThat(tight.evaluate(rule("VELOCITY_COUNT", "{}", Action.HOLD), ctx(1))).isPresent();
    }

    // ---- VELOCITY_AMOUNT: > INR 5,00,000 in 24 h

    @Test
    void velocityAmountFiresOnlyAboveTheCumulativeLimit() {
        CumulativeAmounts amounts = mock(CumulativeAmounts.class);
        VelocityAmountRule r = new VelocityAmountRule(amounts);
        RuleDef def = rule("VELOCITY_AMOUNT", "{\"maxAmountMinor\":50000000}", Action.HOLD);

        when(amounts.total("ACC-1001", NOW)).thenReturn(50_000_000L);
        assertThat(r.evaluate(def, ctx(1))).isEmpty();                            // equal to the limit is allowed
        when(amounts.total("ACC-1001", NOW)).thenReturn(50_000_001L);
        assertThat(r.evaluate(def, ctx(1))).isPresent();
    }

    // ---- NEW_BENEFICIARY_HIGH_VALUE: first transfer to this creditor and >= INR 1,00,000

    @Test
    void newBeneficiaryNeedsBothANewCreditorAndAHighValue() {
        BeneficiaryRepository beneficiaries = mock(BeneficiaryRepository.class);
        NewBeneficiaryRule r = new NewBeneficiaryRule(beneficiaries);
        RuleDef def = rule("NEW_BENEFICIARY_HIGH_VALUE", "{\"thresholdMinor\":10000000}", Action.HOLD);

        when(beneficiaries.exists("ACC-1001", "ACC-2002")).thenReturn(false);
        assertThat(r.evaluate(def, ctx(9_999_999))).isEmpty();                    // new, but below INR 1,00,000
        assertThat(r.evaluate(def, ctx(10_000_000))).isPresent();                 // new and at the threshold
        when(beneficiaries.exists("ACC-1001", "ACC-2002")).thenReturn(true);
        assertThat(r.evaluate(def, ctx(900_000_000))).isEmpty();                  // known creditor: never "new"
    }

    // ---- SANCTIONS: Jaro-Winkler >= 0.92 on names, exact on account references

    private SanctionsRule sanctions(SanctionsRepository.Entry... entries) {
        SanctionsRepository repo = mock(SanctionsRepository.class);
        when(repo.findActive()).thenReturn(List.of(entries));
        return new SanctionsRule(repo);
    }

    private static final RuleDef SANCTIONS = rule("SANCTIONS", "{\"threshold\":0.92}", Action.REJECT);

    @Test
    void sanctionsMatchesAnAccountReferenceExactlyButNotItsNeighbours() {
        SanctionsRule r = sanctions(new SanctionsRepository.Entry(1, null, "ACC-2002", true));
        assertThat(r.evaluate(SANCTIONS, ctxWithName("ACC-2002", null))).isPresent();
        assertThat(r.evaluate(SANCTIONS, ctxWithName("acc-2002 ", null))).isPresent();     // case/space-insensitive
        assertThat(r.evaluate(SANCTIONS, ctxWithName("ACC-2003", null))).isEmpty();        // neighbour: no false positive
        assertThat(r.evaluate(SANCTIONS, ctxWithName("ACC-20020", null))).isEmpty();
    }

    @Test
    void sanctionsFuzzyMatchesCreditorNamesAtTheThreshold() {
        SanctionsRule r = sanctions(new SanctionsRepository.Entry(7, "Ivan Petrov", null, true));
        assertThat(r.evaluate(SANCTIONS, ctxWithName("ACC-3003", "Ivan Petrov"))).isPresent();
        assertThat(r.evaluate(SANCTIONS, ctxWithName("ACC-3003", "IVAN  PETROF"))).isPresent();   // near miss still matches
        assertThat(r.evaluate(SANCTIONS, ctxWithName("ACC-3003", "Maria Garcia"))).isEmpty();
        assertThat(r.evaluate(SANCTIONS, ctxWithName("ACC-3003", null))).isEmpty();               // no name supplied
        // the rule's own threshold applies: at 0.99 a near miss no longer matches
        RuleDef strict = rule("SANCTIONS", "{\"threshold\":0.99}", Action.REJECT);
        assertThat(r.evaluate(strict, ctxWithName("ACC-3003", "Ivan Petrof"))).isEmpty();
        assertThat(r.evaluate(strict, ctxWithName("ACC-3003", "Ivan Petrov"))).isPresent();
    }

    @Test
    void sanctionsWithNoEntriesOrBlankFieldsNeverMatches() {
        assertThat(sanctions().evaluate(SANCTIONS, ctxWithName("ACC-2002", "anyone"))).isEmpty();
        SanctionsRule blanks = sanctions(new SanctionsRepository.Entry(1, " ", " ", true));
        assertThat(blanks.evaluate(SANCTIONS, ctxWithName("ACC-2002", "anyone"))).isEmpty();
    }
}
