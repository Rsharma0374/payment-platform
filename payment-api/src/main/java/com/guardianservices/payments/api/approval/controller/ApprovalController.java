package com.guardianservices.payments.api.approval.controller;

import com.guardianservices.payments.api.approval.dto.DecisionRequest;
import com.guardianservices.payments.api.approval.service.ApprovalService;
import com.guardianservices.payments.api.transfer.dto.TransferResponse;
import io.github.resilience4j.bulkhead.annotation.Bulkhead;
import jakarta.validation.Valid;
import java.util.UUID;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/transfers")
public class ApprovalController {

    private final ApprovalService service;

    public ApprovalController(ApprovalService service) {
        this.service = service;
    }

    @PostMapping("/{id}/approve")
    @Bulkhead(name = "approvals")
    @PreAuthorize("hasRole('CHECKER')")
    public TransferResponse approve(@PathVariable UUID id, Authentication checker) {
        return service.approve(id, checker);
    }

    @PostMapping("/{id}/reject")
    @Bulkhead(name = "approvals")
    @PreAuthorize("hasRole('CHECKER')")
    public TransferResponse reject(@PathVariable UUID id, @Valid @RequestBody(required = false) DecisionRequest body,
                                   Authentication checker) {
        return service.reject(id, body == null ? null : body.reason(), checker);
    }
}
