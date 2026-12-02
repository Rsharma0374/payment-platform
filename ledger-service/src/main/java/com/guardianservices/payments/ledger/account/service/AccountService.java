package com.guardianservices.payments.ledger.account.service;

import com.guardianservices.payments.common.errors.ErrorCode;
import com.guardianservices.payments.common.errors.PaymentsException;
import com.guardianservices.payments.ledger.account.AccountRow;
import com.guardianservices.payments.ledger.account.dto.AccountResponse;
import com.guardianservices.payments.ledger.account.dto.BalanceResponse;
import com.guardianservices.payments.ledger.account.dto.CreateAccountRequest;
import com.guardianservices.payments.ledger.account.dto.StatementResponse;
import com.guardianservices.payments.ledger.account.repository.AccountRepository;
import com.guardianservices.payments.ledger.journal.JournalRepository;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.Currency;
import java.util.regex.Pattern;
import lombok.extern.slf4j.Slf4j;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.guardianservices.payments.common.audit.AuditService;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Slf4j
@Service
public class AccountService {

    static final int MAX_STATEMENT_LINES = 500;
    private static final Pattern ACCOUNT_ID = Pattern.compile("^ACC-\\d{4,12}$");

    private final AccountRepository accounts;
    private final JournalRepository journal;
    private final AuditService audit;
    private final ObjectMapper mapper;

    public AccountService(AccountRepository accounts, JournalRepository journal, AuditService audit,
                          ObjectMapper mapper) {
        this.accounts = accounts;
        this.journal = journal;
        this.audit = audit;
        this.mapper = mapper;
    }

    @Transactional
    public AccountResponse create(CreateAccountRequest req, Authentication caller) {
        try {
            Currency.getInstance(req.currency());
        } catch (IllegalArgumentException e) {
            throw new PaymentsException(ErrorCode.VALIDATION_FAILED, "Unknown ISO 4217 currency");
        }
        if (!accounts.insert(req.accountId(), req.ownerRef(), req.currency(), req.type())) {
            throw new PaymentsException(ErrorCode.CONFLICT, "Account already exists");
        }
        log.info("Account {} created by {}", req.accountId(), caller.getName());
        AccountResponse created = new AccountResponse(req.accountId(), req.ownerRef(), req.currency(),
                req.type().name(), "ACTIVE");
        audit.record(caller.getName(), "ACCOUNT_CREATED", "ACCOUNT", req.accountId(), null, mapper.valueToTree(created));
        return created;
    }

    @Transactional(readOnly = true)
    public BalanceResponse balance(String accountId, Authentication caller) {
        AccountRow acc = readable(accountId, caller);
        return new BalanceResponse(acc.accountId(), acc.currency(), acc.status().name(), acc.postedBalance(),
                acc.heldBalance(), acc.available(), Instant.now());
    }

    @Transactional(readOnly = true)
    public StatementResponse statement(String accountId, LocalDate from, LocalDate to, int limit,
                                       Authentication caller) {
        AccountRow acc = readable(accountId, caller);
        if (from == null) {
            throw new PaymentsException(ErrorCode.VALIDATION_FAILED, "from is required");
        }
        LocalDate end = to == null ? LocalDate.now(ZoneOffset.UTC) : to;
        if (end.isBefore(from)) {
            throw new PaymentsException(ErrorCode.VALIDATION_FAILED, "to must not be before from");
        }
        int capped = Math.max(1, Math.min(limit, MAX_STATEMENT_LINES));
        var lines = journal.statement(accountId, from.atStartOfDay().toInstant(ZoneOffset.UTC),
                end.plusDays(1).atStartOfDay().toInstant(ZoneOffset.UTC), capped);
        return new StatementResponse(acc.accountId(), acc.currency(), from, end, lines);
    }

    /**
     * Object-level authorization (SECURITY A3): CHECKER and OPS may read any account; a MAKER only accounts
     * whose owner_ref is their own subject. Denied and missing accounts are indistinguishable (no enumeration).
     */
    AccountRow readable(String accountId, Authentication caller) {
        if (accountId == null || !ACCOUNT_ID.matcher(accountId).matches()) {
            throw new PaymentsException(ErrorCode.VALIDATION_FAILED, "Invalid account id");
        }
        AccountRow acc = accounts.find(accountId).orElse(null);
        boolean privileged = caller.getAuthorities().stream().map(GrantedAuthority::getAuthority)
                .anyMatch(a -> a.equals("ROLE_OPS") || a.equals("ROLE_CHECKER"));
        boolean allowed = acc != null && (privileged || caller.getName().equals(acc.ownerRef()));
        log.info("authz decision={} resource=account:{} user={}", allowed ? "ALLOW" : "DENY", accountId,
                caller.getName());
        if (!allowed) {
            throw new PaymentsException(ErrorCode.NOT_FOUND, "Account not found");
        }
        return acc;
    }
}
