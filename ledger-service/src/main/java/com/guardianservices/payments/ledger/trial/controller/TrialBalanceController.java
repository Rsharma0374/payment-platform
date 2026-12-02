package com.guardianservices.payments.ledger.trial.controller;

import com.guardianservices.payments.ledger.trial.dto.TrialBalanceResponse;
import com.guardianservices.payments.ledger.trial.service.TrialBalanceService;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/ledger")
public class TrialBalanceController {

    private final TrialBalanceService service;

    public TrialBalanceController(TrialBalanceService service) {
        this.service = service;
    }

    @GetMapping("/trial-balance")
    @PreAuthorize("hasRole('OPS')")
    public TrialBalanceResponse trialBalance() {
        return service.trialBalance();
    }
}
