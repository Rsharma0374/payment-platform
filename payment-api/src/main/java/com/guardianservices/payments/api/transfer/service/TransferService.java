package com.guardianservices.payments.api.transfer.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.guardianservices.payments.common.audit.AuditService;
import com.guardianservices.payments.common.audit.CanonicalJson;
import com.guardianservices.payments.api.config.ApprovalProperties;
import com.guardianservices.payments.api.idempotency.IdempotencyService;
import com.guardianservices.payments.api.idempotency.StoredResponse;
import com.guardianservices.payments.api.transfer.TransferEvents;
import com.guardianservices.payments.api.transfer.TransferMetrics;
import com.guardianservices.payments.api.transfer.TransferRow;
import com.guardianservices.payments.api.transfer.TransferStatus;
import com.guardianservices.payments.api.transfer.dto.SubmitResponse;
import com.guardianservices.payments.api.transfer.dto.TransferPage;
import com.guardianservices.payments.api.transfer.dto.TransferRequest;
import com.guardianservices.payments.api.transfer.dto.TransferResponse;
import com.guardianservices.payments.api.transfer.repository.TransferRepository;
import com.guardianservices.payments.common.errors.ErrorCode;
import com.guardianservices.payments.common.errors.PaymentsException;
import com.guardianservices.payments.common.ids.Ids;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.Currency;
import java.util.UUID;
import lombok.extern.slf4j.Slf4j;
import org.slf4j.MDC;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Slf4j
@Service
public class TransferService {

    /** Result of a submission: the exact body to return and whether it is a replay. */
    public record SubmitResult(StoredResponse response, boolean replay) {
    }

    private static final int MAX_PAGE_SIZE = 200;

    private final TransferRepository transfers;
    private final IdempotencyService idempotency;
    private final AuditService audit;
    private final TransferEvents events;
    private final TransferMetrics metrics;
    private final ApprovalProperties approval;
    private final ObjectMapper mapper;

    public TransferService(TransferRepository transfers, IdempotencyService idempotency, AuditService audit,
                           TransferEvents events, TransferMetrics metrics, ApprovalProperties approval,
                           ObjectMapper mapper) {
        this.transfers = transfers;
        this.idempotency = idempotency;
        this.audit = audit;
        this.events = events;
        this.metrics = metrics;
        this.approval = approval;
        this.mapper = mapper;
    }

    @Transactional
    public SubmitResult submit(TransferRequest req, String idempotencyKeyHeader, Authentication caller) {
        String key = parseKey(idempotencyKeyHeader);
        validate(req);
        String user = caller.getName();
        String hash = CanonicalJson.sha256Hex(CanonicalJson.of(mapper.valueToTree(req)));

        var existing = idempotency.claimOrReplay(key, user, hash);
        if (existing.isPresent()) {
            return new SubmitResult(existing.get(), true);
        }

        boolean needsApproval = req.instructedAmount().minorUnits() >= approval.thresholdMinorUnits();
        boolean ops = hasRole(caller, "ROLE_OPS");
        Instant now = Instant.now();
        TransferRow row = new TransferRow(Ids.newId(), req.endToEndId(), req.debtorAccount(), req.creditorAccount(),
                req.instructedAmount().minorUnits(), req.instructedAmount().currency(), req.remittanceInfo(),
                needsApproval ? TransferStatus.PENDING_APPROVAL : TransferStatus.ACCEPTED, null, user, user,
                ops ? "SKIP" : "ENFORCE", MDC.get("correlationId"),
                needsApproval ? now.plus(approval.expiry()) : null, now, now, 0);
        try {
            transfers.insert(row);
        } catch (DuplicateKeyException e) {
            throw new PaymentsException(ErrorCode.CONFLICT, "endToEndId was already used by this submitter");
        }
        audit.record(user, "TRANSFER_SUBMITTED", "TRANSFER", row.transferId().toString(), null,
                events.snapshot(row));
        if (!needsApproval) {
            events.transferAccepted(row, null);
        }
        metrics.statusSet(row.status());

        StoredResponse response = new StoredResponse(202, write(new SubmitResponse(row.transferId().toString(),
                row.status().name())));
        idempotency.complete(key, user, hash, response);
        log.info("Transfer {} submitted as {}", row.transferId(), row.status());
        return new SubmitResult(response, false);
    }

    @Transactional(readOnly = true)
    public TransferResponse get(UUID id, Authentication caller) {
        TransferRow t = transfers.find(id).orElse(null);
        boolean allowed = t != null && (privileged(caller) || caller.getName().equals(t.makerUserId()));
        log.info("authz decision={} resource=transfer:{} user={}", allowed ? "ALLOW" : "DENY", id, caller.getName());
        if (!allowed) {
            throw new PaymentsException(ErrorCode.NOT_FOUND, "Transfer not found");
        }
        return TransferResponse.of(t);
    }

    /** Makers see only their own transfers; checkers and OPS see all. */
    @Transactional(readOnly = true)
    public TransferPage list(String status, LocalDate from, LocalDate to, int page, int size, Authentication caller) {
        TransferStatus st = null;
        if (status != null && !status.isBlank()) {
            try {
                st = TransferStatus.valueOf(status);
            } catch (IllegalArgumentException e) {
                throw new PaymentsException(ErrorCode.VALIDATION_FAILED, "Unknown status filter");
            }
        }
        if (from != null && to != null && to.isBefore(from)) {
            throw new PaymentsException(ErrorCode.VALIDATION_FAILED, "to must not be before from");
        }
        int cappedSize = Math.max(1, Math.min(size, MAX_PAGE_SIZE));
        int cappedPage = Math.max(0, page);
        var rows = transfers.search(privileged(caller) ? null : caller.getName(), st,
                from == null ? null : from.atStartOfDay().toInstant(ZoneOffset.UTC),
                to == null ? null : to.plusDays(1).atStartOfDay().toInstant(ZoneOffset.UTC),
                cappedSize, cappedPage * cappedSize);
        return new TransferPage(rows.stream().map(TransferResponse::of).toList(), cappedPage, cappedSize);
    }

    // ------------------------------------------------------------------------------------------

    private static String parseKey(String header) {
        if (header == null || header.isBlank()) {
            throw new PaymentsException(ErrorCode.IDEMPOTENCY_KEY_REQUIRED, "Idempotency-Key header is required");
        }
        try {
            return UUID.fromString(header.trim()).toString();
        } catch (IllegalArgumentException e) {
            throw new PaymentsException(ErrorCode.IDEMPOTENCY_KEY_REQUIRED, "Idempotency-Key must be a UUID");
        }
    }

    private static void validate(TransferRequest req) {
        try {
            Currency.getInstance(req.instructedAmount().currency());
        } catch (IllegalArgumentException e) {
            throw new PaymentsException(ErrorCode.VALIDATION_FAILED, "Unknown ISO 4217 currency");
        }
        if (req.debtorAccount().equals(req.creditorAccount())) {
            throw new PaymentsException(ErrorCode.VALIDATION_FAILED, "Debtor and creditor accounts must differ");
        }
    }

    /** Canonical (sorted, compact) JSON, so the original response and every replay are byte-identical. */
    private String write(SubmitResponse body) {
        return CanonicalJson.of(mapper.valueToTree(body));
    }

    static boolean privileged(Authentication caller) {
        return hasRole(caller, "ROLE_CHECKER") || hasRole(caller, "ROLE_OPS");
    }

    static boolean hasRole(Authentication caller, String role) {
        return caller.getAuthorities().stream().map(GrantedAuthority::getAuthority).anyMatch(role::equals);
    }
}
