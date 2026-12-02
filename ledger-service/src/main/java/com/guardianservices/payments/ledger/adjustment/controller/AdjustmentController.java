package com.guardianservices.payments.ledger.adjustment.controller;

import com.guardianservices.payments.ledger.adjustment.dto.AdjustmentRequest;
import com.guardianservices.payments.ledger.adjustment.dto.AdjustmentResponse;
import com.guardianservices.payments.ledger.adjustment.service.AdjustmentService;
import jakarta.validation.Valid;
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
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/adjustments")
public class AdjustmentController {

    private final AdjustmentService service;

    public AdjustmentController(AdjustmentService service) {
        this.service = service;
    }

    @PostMapping
    @PreAuthorize("hasRole('OPS')")
    public ResponseEntity<AdjustmentResponse> request(@Valid @RequestBody AdjustmentRequest request,
                                                      Authentication caller) {
        return ResponseEntity.status(HttpStatus.ACCEPTED).body(service.request(request, caller));
    }

    @PostMapping("/{id}/approve")
    @PreAuthorize("hasRole('OPS')")
    public AdjustmentResponse approve(@PathVariable UUID id, Authentication caller) {
        return service.approve(id, caller);
    }

    @PostMapping("/{id}/reject")
    @PreAuthorize("hasRole('OPS')")
    public AdjustmentResponse reject(@PathVariable UUID id, Authentication caller) {
        return service.reject(id, caller);
    }

    @GetMapping("/{id}")
    @PreAuthorize("hasRole('OPS')")
    public AdjustmentResponse get(@PathVariable UUID id) {
        return service.get(id);
    }
}
