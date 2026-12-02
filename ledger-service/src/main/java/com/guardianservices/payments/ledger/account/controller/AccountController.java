package com.guardianservices.payments.ledger.account.controller;

import com.guardianservices.payments.ledger.account.dto.AccountResponse;
import com.guardianservices.payments.ledger.account.dto.BalanceResponse;
import com.guardianservices.payments.ledger.account.dto.CreateAccountRequest;
import com.guardianservices.payments.ledger.account.dto.StatementResponse;
import com.guardianservices.payments.ledger.account.service.AccountService;
import jakarta.validation.Valid;
import java.time.LocalDate;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/accounts")
public class AccountController {

    private final AccountService service;

    public AccountController(AccountService service) {
        this.service = service;
    }

    @PostMapping
    @PreAuthorize("hasRole('OPS')")
    public ResponseEntity<AccountResponse> create(@Valid @RequestBody CreateAccountRequest request,
                                                  Authentication caller) {
        return ResponseEntity.status(HttpStatus.CREATED).body(service.create(request, caller));
    }

    @GetMapping("/{accountId}/balance")
    @PreAuthorize("hasAnyRole('OPS','MAKER','CHECKER')")
    public BalanceResponse balance(@PathVariable String accountId, Authentication caller) {
        return service.balance(accountId, caller);
    }

    @GetMapping("/{accountId}/statement")
    @PreAuthorize("hasAnyRole('OPS','MAKER','CHECKER')")
    public StatementResponse statement(@PathVariable String accountId,
            @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to,
            @RequestParam(defaultValue = "100") int limit, Authentication caller) {
        return service.statement(accountId, from, to, limit, caller);
    }
}
