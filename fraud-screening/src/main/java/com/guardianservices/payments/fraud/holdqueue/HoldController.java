package com.guardianservices.payments.fraud.holdqueue;

import com.guardianservices.payments.fraud.holdqueue.dto.HoldResponse;
import com.guardianservices.payments.fraud.holdqueue.dto.ResolveRequest;
import jakarta.validation.Valid;
import java.util.List;
import java.util.UUID;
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
@RequestMapping("/api/v1/fraud/holds")
public class HoldController {

    private final HoldService service;

    public HoldController(HoldService service) {
        this.service = service;
    }

    @GetMapping
    @PreAuthorize("hasAnyRole('CHECKER','OPS')")
    public List<HoldResponse> list(@RequestParam(defaultValue = "OPEN") String status,
                                   @RequestParam(defaultValue = "0") int page, @RequestParam(defaultValue = "50") int size) {
        return service.list(status, page, size);
    }

    @GetMapping("/{id}")
    @PreAuthorize("hasAnyRole('CHECKER','OPS')")
    public HoldResponse get(@PathVariable UUID id) {
        return service.get(id);
    }

    @PostMapping("/{id}/release")
    @PreAuthorize("hasAnyRole('CHECKER','OPS')")
    public HoldResponse release(@PathVariable UUID id, @Valid @RequestBody(required = false) ResolveRequest body,
                                Authentication caller) {
        return service.release(id, body == null ? null : body.reason(), caller);
    }

    @PostMapping("/{id}/reject")
    @PreAuthorize("hasAnyRole('CHECKER','OPS')")
    public HoldResponse reject(@PathVariable UUID id, @Valid @RequestBody(required = false) ResolveRequest body,
                               Authentication caller) {
        return service.reject(id, body == null ? null : body.reason(), caller);
    }
}
