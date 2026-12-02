package com.guardianservices.payments.ledger.settlement.controller;

import com.guardianservices.payments.ledger.settlement.dto.SettlementPage;
import com.guardianservices.payments.ledger.settlement.service.SettlementService;
import java.time.LocalDate;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/ledger")
public class SettlementController {

    private final SettlementService service;

    public SettlementController(SettlementService service) {
        this.service = service;
    }

    /** Used by the reconciliation service account (OPS). Cursor-paged by posting id. */
    @GetMapping("/settlement-postings")
    @PreAuthorize("hasRole('OPS')")
    public SettlementPage postings(@RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate date,
                                   @RequestParam(defaultValue = "0") long afterId,
                                   @RequestParam(defaultValue = "500") int limit, Authentication caller) {
        return service.postings(date, afterId, limit, caller.getName());
    }
}
