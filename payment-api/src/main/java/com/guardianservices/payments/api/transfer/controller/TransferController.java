package com.guardianservices.payments.api.transfer.controller;

import com.guardianservices.payments.api.transfer.dto.TransferPage;
import com.guardianservices.payments.api.transfer.dto.TransferRequest;
import com.guardianservices.payments.api.transfer.dto.TransferResponse;
import com.guardianservices.payments.api.transfer.service.TransferService;
import io.github.resilience4j.bulkhead.annotation.Bulkhead;
import jakarta.validation.Valid;
import java.net.URI;
import java.time.LocalDate;
import java.util.UUID;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/transfers")
public class TransferController {

    private final TransferService service;

    public TransferController(TransferService service) {
        this.service = service;
    }

    @PostMapping(produces = MediaType.APPLICATION_JSON_VALUE)
    @Bulkhead(name = "transfers-write")
    @PreAuthorize("hasAnyRole('MAKER','OPS')")
    public ResponseEntity<String> submit(@Valid @RequestBody TransferRequest request,
            @RequestHeader(name = "Idempotency-Key", required = false) String idempotencyKey,
            Authentication caller) {
        var result = service.submit(request, idempotencyKey, caller);
        ResponseEntity.BodyBuilder res = ResponseEntity.status(HttpStatusCode.valueOf(result.response().status()))
                .contentType(MediaType.APPLICATION_JSON);
        if (result.replay()) {
            res.header("Idempotent-Replay", "true");
        }
        String body = result.response().body();
        return res.header("Location", location(body)).body(body);
    }

    @GetMapping("/{id}")
    @Bulkhead(name = "transfers-read")
    @PreAuthorize("hasAnyRole('MAKER','CHECKER','OPS')")
    public TransferResponse get(@PathVariable UUID id, Authentication caller) {
        return service.get(id, caller);
    }

    @GetMapping
    @Bulkhead(name = "transfers-read")
    @PreAuthorize("hasAnyRole('MAKER','CHECKER','OPS')")
    public TransferPage list(@RequestParam(required = false) String status,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to,
            @RequestParam(defaultValue = "0") int page, @RequestParam(defaultValue = "50") int size,
            Authentication caller) {
        return service.list(status, from, to, page, size, caller);
    }

    private static String location(String body) {
        // the stored body is {"transferId":"...","status":"..."}; read the id without re-serialising
        int i = body.indexOf("\"transferId\":\"");
        String id = body.substring(i + 14, body.indexOf('"', i + 14));
        return URI.create("/api/v1/transfers/" + id).toString();
    }
}
