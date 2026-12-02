package com.guardianservices.payments.ledger.commands;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.guardianservices.payments.common.events.EventEnvelope;
import com.guardianservices.payments.ledger.support.LedgerIntegrationTest;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

class LedgerCommandsIT extends LedgerIntegrationTest {

    private static final String IN_FLIGHT = "ACC-900001";

    @Autowired LedgerCommandService service;

    private long inFlight() {
        return account(IN_FLIGHT).postedBalance();
    }

    private long debitsMinusCredits(String transferId) {
        Long v = jdbc.queryForObject("SELECT COALESCE(SUM(CASE p.direction WHEN 'DR' THEN p.amount_minor "
                + "ELSE -p.amount_minor END), 0) FROM postings p JOIN journal_entries e ON e.entry_id = p.entry_id "
                + "WHERE e.transfer_id = ?", Long.class, transferId);
        return v == null ? 0 : v;
    }

    // ---------------------------------------------------------------- HoldFunds

    @Test
    void holdFundsReservesAvailableBalanceWithoutJournalEntry() {
        String debtor = customer(10_000);
        String t = transferId();

        EventEnvelope reply = send("HoldFunds", t, accountAmount(debtor, 4_000));

        assertThat(reply.type()).isEqualTo("FundsHeld");
        assertThat(reply.causationId()).isNotBlank();
        assertThat(reply.payload().get("commandId").asText()).isEqualTo(reply.causationId());
        assertThat(reply.producer()).isEqualTo("ledger-service");
        assertThat(account(debtor).heldBalance()).isEqualTo(4_000);
        assertThat(account(debtor).postedBalance()).isEqualTo(10_000);
        assertThat(account(debtor).available()).isEqualTo(6_000);
        assertThat(entryCount(t)).isZero();
    }

    @Test
    void insufficientFundsIsRejectedWithNoHoldAndNoJournalEntry() {
        String debtor = customer(1_000);
        String t = transferId();

        EventEnvelope reply = send("HoldFunds", t, accountAmount(debtor, 5_000));

        assertThat(reply.type()).isEqualTo("HoldRejected");
        assertThat(reason(reply)).isEqualTo("INSUFFICIENT_FUNDS");
        assertThat(account(debtor).heldBalance()).isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM holds WHERE transfer_id = ?", Integer.class, t)).isZero();
        assertThat(entryCount(t)).isZero();
    }

    @Test
    void holdsStackAgainstAvailableNotPostedBalance() {
        String debtor = customer(1_000);
        assertThat(send("HoldFunds", transferId(), accountAmount(debtor, 700)).type()).isEqualTo("FundsHeld");
        EventEnvelope second = send("HoldFunds", transferId(), accountAmount(debtor, 400));
        assertThat(second.type()).isEqualTo("HoldRejected");
        assertThat(reason(second)).isEqualTo("INSUFFICIENT_FUNDS");
    }

    @Test
    void holdRejectedForFrozenUnknownAndWrongCurrencyAccounts() {
        String frozen = customer(1_000);
        jdbc.update("UPDATE accounts SET status = 'FROZEN' WHERE account_id = ?", frozen);
        assertThat(reason(send("HoldFunds", transferId(), accountAmount(frozen, 10)))).isEqualTo("ACCOUNT_FROZEN");

        assertThat(reason(send("HoldFunds", transferId(), accountAmount("ACC-70000001", 10))))
                .isEqualTo("ACCOUNT_NOT_FOUND");

        String inr = customer(1_000);
        assertThat(reason(send("HoldFunds", transferId(),
                Map.of("accountId", inr, "amountMinor", 10, "currency", "USD")))).isEqualTo("CURRENCY_MISMATCH");
    }

    @Test
    void holdFundsEnforcesAccountOwnershipWhenTheCommandNamesAnOwner() {
        String debtor = customer("maker1", 1_000);
        Map<String, Object> asOther = Map.of("accountId", debtor, "amountMinor", 100, "currency", CCY,
                "ownerRef", "maker2");
        EventEnvelope denied = send("HoldFunds", transferId(), asOther);
        assertThat(denied.type()).isEqualTo("HoldRejected");
        assertThat(reason(denied)).isEqualTo("ACCOUNT_NOT_OWNED");
        assertThat(account(debtor).heldBalance()).isZero();

        Map<String, Object> asOwner = Map.of("accountId", debtor, "amountMinor", 100, "currency", CCY,
                "ownerRef", "maker1");
        assertThat(send("HoldFunds", transferId(), asOwner).type()).isEqualTo("FundsHeld");
        // no ownerRef (OPS-initiated): not enforced
        assertThat(send("HoldFunds", transferId(), accountAmount(debtor, 100)).type()).isEqualTo("FundsHeld");
    }

    // ---------------------------------------------------------------- happy path

    @Test
    void holdCaptureCreditMovesMoneyThroughTheInFlightAccountAndBooksBalance() {
        String debtor = customer(10_000);
        String creditor = customer(500);
        String t = transferId();
        long inFlightBefore = inFlight();

        assertThat(send("HoldFunds", t, accountAmount(debtor, 2_500)).type()).isEqualTo("FundsHeld");

        EventEnvelope captured = send("CaptureHold", t, Map.of());
        assertThat(captured.type()).isEqualTo("HoldCaptured");
        assertThat(account(debtor).postedBalance()).isEqualTo(7_500);
        assertThat(account(debtor).heldBalance()).isZero();
        // money is visibly parked, not missing, between capture and credit
        assertThat(inFlight()).isEqualTo(inFlightBefore + 2_500);
        assertThat(debitsMinusCredits(t)).isZero();

        EventEnvelope credited = send("CreditAccount", t, accountAmount(creditor, 2_500));
        assertThat(credited.type()).isEqualTo("AccountCredited");
        assertThat(account(creditor).postedBalance()).isEqualTo(3_000);
        assertThat(inFlight()).isEqualTo(inFlightBefore);
        assertThat(entryCount(t)).isEqualTo(2);
        assertThat(debitsMinusCredits(t)).isZero();
        assertThat(jdbc.queryForObject("SELECT status FROM holds WHERE transfer_id = ?", String.class, t))
                .isEqualTo("CAPTURED");
    }

    @Test
    void captureWithoutHoldAndSecondCaptureAreRefused() {
        String t = transferId();
        assertThat(reason(send("CaptureHold", t, Map.of()))).isEqualTo("HOLD_NOT_FOUND");

        String debtor = customer(1_000);
        String t2 = transferId();
        send("HoldFunds", t2, accountAmount(debtor, 100));
        send("CaptureHold", t2, Map.of());
        assertThat(reason(send("CaptureHold", t2, Map.of()))).isEqualTo("HOLD_NOT_ACTIVE");
        assertThat(account(debtor).postedBalance()).isEqualTo(900);
    }

    // ---------------------------------------------------------------- endToEndId (reconciliation key)

    private String e2eOf(String transferId, String description) {
        return jdbc.queryForObject("SELECT end_to_end_id FROM journal_entries WHERE transfer_id = ? AND description = ?",
                String.class, transferId, description);
    }

    @Test
    void theEndToEndIdIsRecordedOnCaptureCreditAndReversalEntries() {
        String debtor = customer(10_000);
        String creditor = customer(0);
        String ok = transferId();
        send("HoldFunds", ok, accountAmount(debtor, 500));
        send("CaptureHold", ok, Map.of("endToEndId", "E2E-2026-000123"));
        send("CreditAccount", ok, Map.of("accountId", creditor, "amountMinor", 500, "currency", CCY,
                "endToEndId", "E2E-2026-000123"));
        assertThat(e2eOf(ok, "CAPTURE")).isEqualTo("E2E-2026-000123");
        assertThat(e2eOf(ok, "CREDIT")).isEqualTo("E2E-2026-000123");

        String failed = transferId();
        send("HoldFunds", failed, accountAmount(debtor, 300));
        send("CaptureHold", failed, Map.of("endToEndId", "E2E-FAILED-1"));
        send("ReverseCapture", failed, Map.of("endToEndId", "E2E-FAILED-1"));
        assertThat(e2eOf(failed, "REVERSE_CAPTURE")).isEqualTo("E2E-FAILED-1");
    }

    @Test
    void anAbsentEndToEndIdIsTolerated() {
        String debtor = customer(1_000);
        String t = transferId();
        send("HoldFunds", t, accountAmount(debtor, 100));
        send("CaptureHold", t, Map.of());
        assertThat(e2eOf(t, "CAPTURE")).isNull();
    }

    @Test
    void aMalformedEndToEndIdIsAPoisonMessage() {
        String debtor = customer(1_000);
        for (String bad : new String[] {"has space", "x".repeat(36), "'; DROP TABLE accounts;--", "", "=cmd|' /C calc'!A0"}) {
            String t = transferId();
            send("HoldFunds", t, accountAmount(debtor, 10));
            EventEnvelope cmd = command("CaptureHold", t, Map.of("endToEndId", bad));
            assertThatThrownBy(() -> processor.process(cmd)).as(bad).isInstanceOf(IllegalArgumentException.class);
            assertThat(entryCount(t)).as(bad).isZero();
        }
    }

    // ---------------------------------------------------------------- ReleaseHold

    @Test
    void releaseHoldFreesFundsAndIsIdempotentByTransfer() {
        String debtor = customer(1_000);
        String t = transferId();
        send("HoldFunds", t, accountAmount(debtor, 600));

        assertThat(send("ReleaseHold", t, Map.of()).type()).isEqualTo("HoldReleased");
        assertThat(account(debtor).heldBalance()).isZero();
        assertThat(jdbc.queryForObject("SELECT status FROM holds WHERE transfer_id = ?", String.class, t))
                .isEqualTo("RELEASED");

        // a different command for the same transfer: still fine, nothing released twice
        assertThat(send("ReleaseHold", t, Map.of()).type()).isEqualTo("HoldReleased");
        assertThat(account(debtor).heldBalance()).isZero();

        // nothing was held at all (HoldFunds failed earlier in the saga): compensation is a no-op
        assertThat(send("ReleaseHold", transferId(), Map.of()).type()).isEqualTo("HoldReleased");
    }

    @Test
    void capturedHoldCannotBeReleased() {
        String debtor = customer(1_000);
        String t = transferId();
        send("HoldFunds", t, accountAmount(debtor, 300));
        send("CaptureHold", t, Map.of());

        EventEnvelope reply = send("ReleaseHold", t, Map.of());

        assertThat(reply.type()).isEqualTo("ReleaseFailed");
        assertThat(reason(reply)).isEqualTo("HOLD_CAPTURED");
        assertThat(account(debtor).postedBalance()).isEqualTo(700);
    }

    // ---------------------------------------------------------------- compensation

    @Test
    void creditFailureThenReverseCaptureRestoresDebtorWithAReversingEntry() {
        String debtor = customer(10_000);
        String t = transferId();
        long inFlightBefore = inFlight();
        send("HoldFunds", t, accountAmount(debtor, 2_500));
        send("CaptureHold", t, Map.of());

        EventEnvelope failed = send("CreditAccount", t, accountAmount("ACC-70000002", 2_500));
        assertThat(failed.type()).isEqualTo("CreditFailed");
        assertThat(reason(failed)).isEqualTo("ACCOUNT_NOT_FOUND");
        assertThat(inFlight()).isEqualTo(inFlightBefore + 2_500);

        EventEnvelope reversed = send("ReverseCapture", t, Map.of());
        assertThat(reversed.type()).isEqualTo("CaptureReversed");
        assertThat(account(debtor).postedBalance()).isEqualTo(10_000);
        assertThat(inFlight()).isEqualTo(inFlightBefore);
        assertThat(debitsMinusCredits(t)).isZero();

        // never deleted or updated: capture + reversal, the reversal points at the capture
        assertThat(entryCount(t)).isEqualTo(2);
        UUID captureEntry = jdbc.queryForObject("SELECT entry_id FROM journal_entries WHERE transfer_id = ? "
                + "AND kind = 'TRANSFER'", UUID.class, t);
        assertThat(jdbc.queryForObject("SELECT reverses_entry_id FROM journal_entries WHERE transfer_id = ? "
                + "AND kind = 'REVERSAL'", UUID.class, t)).isEqualTo(captureEntry);

        // a second ReverseCapture (new command id) answers with the same entry, posts nothing more
        EventEnvelope again = send("ReverseCapture", t, Map.of());
        assertThat(again.type()).isEqualTo("CaptureReversed");
        assertThat(again.payload().get("entryId").asText()).isEqualTo(reversed.payload().get("entryId").asText());
        assertThat(entryCount(t)).isEqualTo(2);
        assertThat(account(debtor).postedBalance()).isEqualTo(10_000);
    }

    @Test
    void reverseCaptureRefusedOnceCreditHasPosted() {
        String debtor = customer(1_000);
        String creditor = customer(0);
        String t = transferId();
        send("HoldFunds", t, accountAmount(debtor, 400));
        send("CaptureHold", t, Map.of());
        send("CreditAccount", t, accountAmount(creditor, 400));

        EventEnvelope reply = send("ReverseCapture", t, Map.of());

        assertThat(reply.type()).isEqualTo("ReverseFailed");
        assertThat(reason(reply)).isEqualTo("CREDIT_POSTED");
        assertThat(account(creditor).postedBalance()).isEqualTo(400);
        assertThat(send("ReverseCapture", transferId(), Map.of()).type()).isEqualTo("ReverseFailed");
    }

    @Test
    void creditGuardsPreventCreatingMoney() {
        String debtor = customer(1_000);
        String creditor = customer(0);

        // no capture yet
        assertThat(reason(send("CreditAccount", transferId(), accountAmount(creditor, 100))))
                .isEqualTo("CAPTURE_NOT_FOUND");

        String t = transferId();
        send("HoldFunds", t, accountAmount(debtor, 100));
        send("CaptureHold", t, Map.of());
        // amount differs from what was captured
        assertThat(reason(send("CreditAccount", t, accountAmount(creditor, 150)))).isEqualTo("AMOUNT_MISMATCH");
        assertThat(send("CreditAccount", t, accountAmount(creditor, 100)).type()).isEqualTo("AccountCredited");
        // a second credit with a new command id
        assertThat(reason(send("CreditAccount", t, accountAmount(creditor, 100)))).isEqualTo("ALREADY_CREDITED");
        assertThat(account(creditor).postedBalance()).isEqualTo(100);

        String frozen = customer(0);
        jdbc.update("UPDATE accounts SET status = 'FROZEN' WHERE account_id = ?", frozen);
        String t2 = transferId();
        send("HoldFunds", t2, accountAmount(debtor, 50));
        send("CaptureHold", t2, Map.of());
        assertThat(reason(send("CreditAccount", t2, accountAmount(frozen, 50)))).isEqualTo("ACCOUNT_FROZEN");
    }

    // ---------------------------------------------------------------- duplicate delivery

    @Test
    void redeliveredCommandsDoNotDoublePostAndTheStoredReplyIsResent() {
        String debtor = customer(10_000);
        String creditor = customer(0);
        String t = transferId();

        EventEnvelope hold = command("HoldFunds", t, accountAmount(debtor, 1_000));
        processor.process(hold);
        processor.process(hold);
        assertThat(account(debtor).heldBalance()).isEqualTo(1_000);
        List<EventEnvelope> holdReplies = replies(t);
        assertThat(holdReplies).hasSize(2).extracting(EventEnvelope::type).containsOnly("FundsHeld");
        assertThat(holdReplies.get(1).payload().get("holdId")).isEqualTo(holdReplies.get(0).payload().get("holdId"));
        assertThat(holdReplies.get(1).eventId()).isNotEqualTo(holdReplies.get(0).eventId());

        EventEnvelope capture = command("CaptureHold", t, Map.of());
        processor.process(capture);
        processor.process(capture);
        processor.process(capture);
        assertThat(account(debtor).postedBalance()).isEqualTo(9_000);
        assertThat(entryCount(t)).isEqualTo(1);

        EventEnvelope credit = command("CreditAccount", t, accountAmount(creditor, 1_000));
        processor.process(credit);
        processor.process(credit);
        assertThat(account(creditor).postedBalance()).isEqualTo(1_000);
        assertThat(entryCount(t)).isEqualTo(2);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM processed_commands WHERE command_id IN (?, ?, ?)",
                Integer.class, hold.eventId(), capture.eventId(), credit.eventId())).isEqualTo(3);
    }

    @Test
    void redeliveredFailureReplyIsAlsoStoredAndResent() {
        String debtor = customer(100);
        EventEnvelope cmd = command("HoldFunds", transferId(), accountAmount(debtor, 5_000));
        processor.process(cmd);
        processor.process(cmd);
        assertThat(replies(cmd.transferId())).hasSize(2).extracting(EventEnvelope::type).containsOnly("HoldRejected");
    }

    // ---------------------------------------------------------------- contention + poison

    @Test
    void contentionRejectionRepliesWithTheCommandsFailureTypeAndIsIdempotent() {
        String t = transferId();
        EventEnvelope cmd = command("HoldFunds", t, accountAmount(customer(100), 10));
        service.rejectAfterContention(cmd);
        service.rejectAfterContention(cmd);

        List<EventEnvelope> out = replies(t);
        assertThat(out).hasSize(2).extracting(EventEnvelope::type).containsOnly("HoldRejected");
        assertThat(reason(out.get(0))).isEqualTo("CONTENTION");
        assertThat(LedgerCommandService.failureTypeFor("CaptureHold")).isEqualTo("CaptureFailed");
        assertThat(LedgerCommandService.failureTypeFor("CreditAccount")).isEqualTo("CreditFailed");
        assertThat(LedgerCommandService.failureTypeFor("ReleaseHold")).isEqualTo("ReleaseFailed");
        assertThat(LedgerCommandService.failureTypeFor("ReverseCapture")).isEqualTo("ReverseFailed");
    }

    @Test
    void poisonMessagesThrowAndLeaveNoTraceSoTheyCanGoToTheDlq() {
        EventEnvelope unknown = command("Explode", transferId(), Map.of());
        assertThatThrownBy(() -> processor.process(unknown)).isInstanceOf(IllegalArgumentException.class);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM processed_commands WHERE command_id = ?",
                Integer.class, unknown.eventId())).isZero();

        String debtor = customer(100);
        EventEnvelope negative = command("HoldFunds", transferId(), Map.of("accountId", debtor,
                "amountMinor", -5, "currency", CCY));
        assertThatThrownBy(() -> processor.process(negative)).isInstanceOf(IllegalArgumentException.class);

        EventEnvelope badAccount = command("HoldFunds", transferId(), Map.of("accountId", "'; DROP TABLE accounts;--",
                "amountMinor", 5, "currency", CCY));
        assertThatThrownBy(() -> processor.process(badAccount)).isInstanceOf(IllegalArgumentException.class);

        EventEnvelope extra = command("HoldFunds", transferId(), Map.of("accountId", debtor, "amountMinor", 5,
                "currency", CCY, "surprise", true));
        assertThatThrownBy(() -> processor.process(extra)).isInstanceOf(IllegalArgumentException.class);
        assertThat(account(debtor).heldBalance()).isZero();
    }
}
