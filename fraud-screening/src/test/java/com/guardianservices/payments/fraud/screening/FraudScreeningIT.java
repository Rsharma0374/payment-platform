package com.guardianservices.payments.fraud.screening;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.JsonNode;
import com.guardianservices.payments.common.events.EventEnvelope;
import com.guardianservices.payments.common.events.Topics;
import com.guardianservices.payments.common.ids.Ids;
import com.guardianservices.payments.fraud.rules.DependencyUnavailableException;
import com.guardianservices.payments.fraud.rules.RuleRepository;
import com.guardianservices.payments.fraud.rules.SanctionsRepository;
import com.guardianservices.payments.fraud.support.FraudIntegrationTest;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

/** The five default rules end to end through the command handler, against real Postgres and Redis. */
class FraudScreeningIT extends FraudIntegrationTest {

    private static final long SMALL = 50_000;                  // INR 500: trips no rule
    private static final long LAKH = 10_000_000;               // INR 1,00,000
    private static final long TEN_LAKH = 100_000_000;          // INR 10,00,000

    @Autowired SanctionsRepository sanctions;
    @Autowired RuleRepository rules;
    @Autowired MeterRegistry meters;

    private JsonNode decisionRow(String transferId) {
        return json(jdbc.queryForObject("SELECT jsonb_build_object('decision', decision, 'rules', rules_fired)::text "
                + "FROM decisions WHERE transfer_id = ?::uuid ORDER BY decided_at DESC LIMIT 1", String.class,
                transferId));
    }

    // ---------------------------------------------------------------- approved

    @Test
    void aCleanTransferIsApprovedAndRecorded() {
        String debtor = account();
        String creditor = account();
        double before = meters.counter("fraud.decisions", "decision", "APPROVED", "rule", "none").count();

        Screened s = screen(debtor, creditor, SMALL);

        assertThat(s.reply().type()).isEqualTo("ScreeningApproved");
        assertThat(s.reply().payload().get("commandId").asText()).isEqualTo(s.command().eventId().toString());
        assertThat(s.reply().causationId()).isEqualTo(s.command().eventId().toString());
        assertThat(s.reply().correlationId()).isEqualTo(s.command().correlationId());
        assertThat(s.reply().sagaId()).isEqualTo(s.command().sagaId());
        assertThat(s.reply().producer()).isEqualTo("fraud-screening");
        assertThat(decisionRow(s.transferId()).get("decision").asText()).isEqualTo("APPROVED");
        assertThat(decisionRow(s.transferId()).get("rules")).isEmpty();
        assertThat(count("SELECT count(*) FROM holds WHERE transfer_id = ?::uuid", s.transferId())).isZero();
        assertThat(count("SELECT count(*) FROM beneficiaries WHERE debtor_account = ? AND creditor_account = ?",
                debtor, creditor)).isEqualTo(1);
        assertThat(meters.counter("fraud.decisions", "decision", "APPROVED", "rule", "none").count())
                .isEqualTo(before + 1);
    }

    // ---------------------------------------------------------------- SINGLE_AMOUNT + hold bookkeeping

    @Test
    void aSingleTransferAtTenLakhIsHeldAndTheHoldRemembersTheCommand() {
        String debtor = account();
        String creditor = account();

        Screened s = screen(debtor, creditor, TEN_LAKH);

        assertThat(s.reply().type()).isEqualTo("ScreeningHeld");
        assertThat(s.reply().payload().get("reasons")).extracting(JsonNode::asText)
                .containsExactlyInAnyOrder("SINGLE_AMOUNT", "VELOCITY_AMOUNT", "NEW_BENEFICIARY_HIGH_VALUE");
        var hold = jdbc.queryForMap("SELECT * FROM holds WHERE transfer_id = ?::uuid", s.transferId());
        assertThat(hold.get("status")).isEqualTo("OPEN");
        assertThat(hold.get("command_id").toString()).isEqualTo(s.command().eventId().toString());   // for the release
        assertThat(hold.get("saga_id")).isEqualTo(s.command().sagaId());
        assertThat(hold.get("correlation_id")).isEqualTo(s.command().correlationId());
        assertThat(hold.get("maker_user_id")).isEqualTo("maker1");
        assertThat(hold.get("debtor_account")).isEqualTo(debtor);
        assertThat(hold.get("creditor_account")).isEqualTo(creditor);
        assertThat(hold.get("amount_minor")).isEqualTo(TEN_LAKH);
        assertThat(hold.get("reason")).isEqualTo("SINGLE_AMOUNT");                  // the first by priority decided
        assertThat(hold.get("decision_id")).isNotNull();
        assertThat(decisionRow(s.transferId()).get("rules")).hasSize(3);            // every rule that fired is recorded
        assertThat(outbox(s.transferId(), Topics.FRAUD_HOLD_QUEUE)).extracting(EventEnvelope::type)
                .containsExactly("HoldOpened");
        // a held transfer is not yet a known beneficiary
        assertThat(count("SELECT count(*) FROM beneficiaries WHERE debtor_account = ?", debtor)).isZero();
    }

    @Test
    void aLargeTransferToAKnownBeneficiaryBelowTheCumulativeLimitIsApproved() {
        String debtor = account();
        String creditor = account();
        screen(debtor, creditor, SMALL);                                            // makes the creditor known
        assertThat(screen(debtor, creditor, 40_000_000).reply().type()).isEqualTo("ScreeningApproved");   // INR 4,00,000
    }

    // ---------------------------------------------------------------- VELOCITY_COUNT

    @Test
    void morethanFiveTransfersInAMinuteIsHeld() {
        String debtor = account();
        velocity.counts.put(debtor, 5);
        assertThat(screen(debtor, account(), SMALL).reply().type()).isEqualTo("ScreeningApproved");
        velocity.counts.put(debtor, 6);
        Screened s = screen(debtor, account(), SMALL);
        assertThat(s.reply().type()).isEqualTo("ScreeningHeld");
        assertThat(s.reply().payload().get("reasons")).extracting(JsonNode::asText).containsExactly("VELOCITY_COUNT");
    }

    // ---------------------------------------------------------------- VELOCITY_AMOUNT (Redis)

    @Test
    void cumulativeAmountOverFiveLakhIn24HoursIsHeldAndCountsEachTransferOnce() {
        String debtor = account();
        long twoLakhFifty = 25_000_000;
        // known beneficiary so NEW_BENEFICIARY_HIGH_VALUE does not also fire
        String creditor = account();
        screen(debtor, creditor, SMALL);                                            // 500 rupees
        assertThat(screen(debtor, creditor, twoLakhFifty).reply().type()).isEqualTo("ScreeningApproved");   // 2,50,500
        Screened third = screen(debtor, creditor, twoLakhFifty);                                           // 5,01,000 > 5,00,000
        assertThat(third.reply().type()).isEqualTo("ScreeningHeld");
        assertThat(third.reply().payload().get("reasons")).extracting(JsonNode::asText)
                .containsExactly("VELOCITY_AMOUNT");

        // re-delivering that same command neither re-evaluates nor adds to the total
        screening.handle(third.command());
        assertThat(replies(third.transferId())).hasSize(2).extracting(EventEnvelope::type).containsOnly("ScreeningHeld");
        assertThat(count("SELECT count(*) FROM decisions WHERE transfer_id = ?::uuid", third.transferId())).isEqualTo(1);
    }

    // ---------------------------------------------------------------- NEW_BENEFICIARY_HIGH_VALUE

    @Test
    void aFirstTransferOfOneLakhToANewCreditorIsHeldButSmallOnesAreNot() {
        String debtor = account();
        String creditor = account();
        assertThat(screen(debtor, creditor, LAKH - 1).reply().type()).isEqualTo("ScreeningApproved");   // and now known
        Screened other = screen(debtor, account(), LAKH);
        assertThat(other.reply().type()).isEqualTo("ScreeningHeld");
        assertThat(other.reply().payload().get("reasons")).extracting(JsonNode::asText)
                .containsExactly("NEW_BENEFICIARY_HIGH_VALUE");
        // to the creditor already paid, the same amount sails through
        assertThat(screen(debtor, creditor, LAKH).reply().type()).isEqualTo("ScreeningApproved");
    }

    @Test
    void anotherDebtorPayingTheSameCreditorIsStillNewForThemselves() {
        String creditor = account();
        screen(account(), creditor, SMALL);
        assertThat(screen(account(), creditor, LAKH).reply().type()).isEqualTo("ScreeningHeld");
    }

    // ---------------------------------------------------------------- SANCTIONS

    @Test
    void aSanctionedCreditorAccountIsRejectedWithNoHoldAndNoBeneficiary() {
        String creditor = account();
        sanctions.insert(null, creditor, "test");
        String debtor = account();

        Screened s = screen(debtor, creditor, SMALL);

        assertThat(s.reply().type()).isEqualTo("ScreeningRejected");
        assertThat(s.reply().payload().get("reason").asText()).isEqualTo("SANCTIONS");
        assertThat(decisionRow(s.transferId()).get("decision").asText()).isEqualTo("REJECTED");
        assertThat(count("SELECT count(*) FROM holds WHERE transfer_id = ?::uuid", s.transferId())).isZero();
        assertThat(count("SELECT count(*) FROM beneficiaries WHERE creditor_account = ?", creditor)).isZero();
    }

    @Test
    void decisionMetricsCountEachDecisionOnceAgainstTheRuleThatDecidedIt() {
        double rejected = meters.counter("fraud.decisions", "decision", "REJECTED", "rule", "SANCTIONS").count();
        double velocityRejected = meters.counter("fraud.decisions", "decision", "REJECTED", "rule", "VELOCITY_COUNT").count();
        double held = meters.counter("fraud.decisions", "decision", "HELD", "rule", "SINGLE_AMOUNT").count();
        String creditor = account();
        sanctions.insert(null, creditor, "test");
        String debtor = account();
        velocity.counts.put(debtor, 99);                                            // also trips VELOCITY_COUNT
        screen(debtor, creditor, SMALL);                                            // rejected: SANCTIONS decides
        screen(account(), account(), TEN_LAKH);                                     // held: SINGLE_AMOUNT decides

        assertThat(meters.counter("fraud.decisions", "decision", "REJECTED", "rule", "SANCTIONS").count())
                .isEqualTo(rejected + 1);
        assertThat(meters.counter("fraud.decisions", "decision", "REJECTED", "rule", "VELOCITY_COUNT").count())
                .isEqualTo(velocityRejected);                                       // fired, but did not decide
        assertThat(meters.counter("fraud.decisions", "decision", "HELD", "rule", "SINGLE_AMOUNT").count())
                .isEqualTo(held + 1);
    }

    @Test
    void aNeighbouringAccountOfASanctionedOneIsNotRejected() {
        long id = 20_000_000L + (long) (Math.random() * 1_000_000);
        String sanctioned = "ACC-" + id;
        String neighbour = "ACC-" + (id + 1);
        sanctions.insert(null, sanctioned, "test");
        assertThat(screen(account(), neighbour, SMALL).reply().type()).isEqualTo("ScreeningApproved");
        assertThat(screen(account(), sanctioned, SMALL).reply().type()).isEqualTo("ScreeningRejected");
    }

    @Test
    void aCreditorNameThatNearlyMatchesASanctionedNameIsRejected() {
        String name = "Sergei Volkov " + UUID.randomUUID().toString().substring(0, 6);
        sanctions.insert(name, null, "test");
        assertThat(screen(account(), account(), SMALL, "maker1", name.toUpperCase()).reply().type())
                .isEqualTo("ScreeningRejected");
        assertThat(screen(account(), account(), SMALL, "maker1", "Completely Different").reply().type())
                .isEqualTo("ScreeningApproved");
    }

    @Test
    void aRejectBeatsAHoldAndBothAreOnTheRecord() {
        String creditor = account();
        sanctions.insert(null, creditor, "test");

        Screened s = screen(account(), creditor, TEN_LAKH);              // would also be held (single + new beneficiary)

        assertThat(s.reply().type()).isEqualTo("ScreeningRejected");
        assertThat(count("SELECT count(*) FROM holds WHERE transfer_id = ?::uuid", s.transferId())).isZero();
        assertThat(decisionRow(s.transferId()).get("rules")).extracting(n -> n.get("type").asText())
                .contains("SANCTIONS", "SINGLE_AMOUNT");
    }

    // ---------------------------------------------------------------- rule configuration is read live

    @Test
    void aDisabledRuleNoLongerFires() {
        var count = rules.findByType("VELOCITY_COUNT").orElseThrow();
        String debtor = account();
        velocity.counts.put(debtor, 50);
        assertThat(screen(debtor, account(), SMALL).reply().type()).isEqualTo("ScreeningHeld");
        rules.update("VELOCITY_COUNT", count.params().toString(), count.action(), false, count.priority(), "test");
        try {
            assertThat(screen(debtor, account(), SMALL).reply().type()).isEqualTo("ScreeningApproved");
        } finally {
            rules.update("VELOCITY_COUNT", count.params().toString(), count.action(), count.enabled(),
                    count.priority(), "restore");
        }
        assertThat(screen(debtor, account(), SMALL).reply().type()).isEqualTo("ScreeningHeld");   // back on
    }

    // ---------------------------------------------------------------- idempotency and failure handling

    @Test
    void aRedeliveredCommandReplaysTheStoredReplyWithAFreshEventId() {
        Screened s = screen(account(), account(), TEN_LAKH);
        screening.handle(s.command());
        screening.handle(s.command());

        List<EventEnvelope> all = replies(s.transferId());
        assertThat(all).hasSize(3).extracting(EventEnvelope::type).containsOnly("ScreeningHeld");
        assertThat(all.stream().map(EventEnvelope::eventId).distinct()).hasSize(3);
        assertThat(all).allSatisfy(r -> assertThat(r.payload().get("commandId").asText())
                .isEqualTo(s.command().eventId().toString()));
        assertThat(count("SELECT count(*) FROM decisions WHERE transfer_id = ?::uuid", s.transferId())).isEqualTo(1);
        assertThat(count("SELECT count(*) FROM holds WHERE transfer_id = ?::uuid", s.transferId())).isEqualTo(1);
        assertThat(count("SELECT count(*) FROM processed_commands WHERE command_id = ?::uuid",
                s.command().eventId().toString())).isEqualTo(1);
    }

    @Test
    void whenARuleInputIsUnavailableNothingIsDecidedOrRemembered() {
        String debtor = account();
        velocity.failure = new DependencyUnavailableException("stream rebalancing");
        String transferId = Ids.newId().toString();
        EventEnvelope cmd = screenCommand(transferId, debtor, account(), SMALL);
        try {
            assertThatThrownBy(() -> screening.handle(cmd)).isInstanceOf(DependencyUnavailableException.class);
        } finally {
            velocity.failure = null;
        }
        // no guess was made: no decision, no reply, and the command id is free to be processed again
        assertThat(count("SELECT count(*) FROM decisions WHERE transfer_id = ?::uuid", transferId)).isZero();
        assertThat(count("SELECT count(*) FROM processed_commands WHERE command_id = ?::uuid",
                cmd.eventId().toString())).isZero();
        assertThat(replies(transferId)).isEmpty();
        screening.handle(cmd);
        assertThat(replies(transferId)).extracting(EventEnvelope::type).containsExactly("ScreeningApproved");
    }

    @Test
    void poisonCommandsAreRejectedAndLeaveNoTrace() {
        String t = Ids.newId().toString();
        String d = account();
        String c = account();
        List<EventEnvelope> poison = List.of(
                new EventEnvelope(Ids.newId(), "Explode", 1, Instant.now(), "c", null, "s", t, "x",
                        mapper.valueToTree(Map.of())),
                screenCommand(t, "'; DROP TABLE rules;--", c, SMALL),
                screenCommand(t, d, "bad", SMALL),
                screenCommand(t, d, c, 0),
                screenCommand(t, d, c, -5),
                screenCommand("not-a-uuid", d, c, SMALL),
                new EventEnvelope(Ids.newId(), "ScreenTransfer", 1, Instant.now(), "c", null, "s", t, "x", null),
                new EventEnvelope(Ids.newId(), "ScreenTransfer", 1, Instant.now(), "c", null, "s", t, "x",
                        mapper.valueToTree(Map.of("debtorAccount", d, "creditorAccount", c, "amountMinor", 5.5,
                                "currency", "INR"))),
                new EventEnvelope(Ids.newId(), "ScreenTransfer", 1, Instant.now(), "c", null, "s", t, "x",
                        mapper.valueToTree(Map.of("debtorAccount", d, "creditorAccount", c, "amountMinor", 5,
                                "currency", "RUPEES"))));
        for (EventEnvelope bad : poison) {
            assertThatThrownBy(() -> screening.handle(bad)).isInstanceOf(IllegalArgumentException.class);
            assertThat(count("SELECT count(*) FROM processed_commands WHERE command_id = ?::uuid",
                    bad.eventId().toString())).isZero();
        }
        assertThat(count("SELECT count(*) FROM rules")).isEqualTo(5);
    }
}
