package com.guardianservices.payments.api.transfer;

import java.util.Set;

/** Transfer states (ARCHITECTURE section 5.1). payment-api is the only writer of the stored status. */
public enum TransferStatus {
    PENDING_APPROVAL, ACCEPTED, REJECTED, EXPIRED,
    FUNDS_HELD, SCREENED, FRAUD_HOLD, CAPTURED, CREDITED, COMPLETED, FAILED;

    private static final Set<TransferStatus> TERMINAL = Set.of(REJECTED, EXPIRED, COMPLETED, FAILED);
    /** States the orchestrator is allowed to report through TransferStatusChanged. */
    private static final Set<TransferStatus> REPORTABLE =
            Set.of(FUNDS_HELD, SCREENED, FRAUD_HOLD, CAPTURED, CREDITED, COMPLETED, FAILED);

    public boolean isTerminal() {
        return TERMINAL.contains(this);
    }

    public boolean isReportableByOrchestrator() {
        return REPORTABLE.contains(this);
    }
}
