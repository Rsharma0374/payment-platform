package com.guardianservices.payments.fraud.admin;

import com.fasterxml.jackson.databind.JsonNode;
import com.guardianservices.payments.fraud.admin.dto.ChangeResponse;
import com.guardianservices.payments.fraud.admin.dto.RuleChangeRequest;
import com.guardianservices.payments.fraud.admin.dto.SanctionChangeRequest;
import com.guardianservices.payments.fraud.rules.SanctionsRepository;
import jakarta.validation.Valid;
import java.util.List;
import java.util.UUID;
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
@RequestMapping("/api/v1/fraud/admin")
public class AdminController {

    private final AdminService service;

    public AdminController(AdminService service) {
        this.service = service;
    }

    @GetMapping("/rules")
    @PreAuthorize("hasAnyRole('ADMIN','OPS')")
    public List<JsonNode> rules() {
        return service.listRules();
    }

    @GetMapping("/sanctions")
    @PreAuthorize("hasAnyRole('ADMIN','OPS')")
    public List<SanctionsRepository.Entry> sanctions() {
        return service.listSanctions();
    }

    @PostMapping("/rule-changes")
    @PreAuthorize("hasRole('ADMIN')")
    public ResponseEntity<ChangeResponse> proposeRuleChange(@Valid @RequestBody RuleChangeRequest request,
                                                            Authentication caller) {
        return ResponseEntity.status(HttpStatus.ACCEPTED).body(service.requestRuleChange(request, caller));
    }

    @PostMapping("/sanction-changes")
    @PreAuthorize("hasRole('ADMIN')")
    public ResponseEntity<ChangeResponse> proposeSanctionChange(@Valid @RequestBody SanctionChangeRequest request,
                                                                Authentication caller) {
        return ResponseEntity.status(HttpStatus.ACCEPTED).body(service.requestSanctionChange(request, caller));
    }

    @GetMapping("/changes")
    @PreAuthorize("hasRole('ADMIN')")
    public List<ChangeResponse> changes(@RequestParam(required = false) String status) {
        return service.listChanges(status);
    }

    @PostMapping("/changes/{id}/approve")
    @PreAuthorize("hasRole('ADMIN')")
    public ChangeResponse approve(@PathVariable UUID id, Authentication caller) {
        return service.approve(id, caller);
    }

    @PostMapping("/changes/{id}/reject")
    @PreAuthorize("hasRole('ADMIN')")
    public ChangeResponse reject(@PathVariable UUID id, Authentication caller) {
        return service.reject(id, caller);
    }
}
