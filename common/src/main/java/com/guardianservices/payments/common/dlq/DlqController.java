package com.guardianservices.payments.common.dlq;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Min;
import java.util.List;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** OPS-only view of, and replay from, the dead-letter topics of the topics this service consumes. */
@RestController
@RequestMapping("/api/v1/ops/dlq")
public class DlqController {

    /** Replay {@code count} dead letters of one partition starting at {@code fromOffset}. */
    public record ReplayRequest(@Min(0) int partition, @Min(0) long fromOffset, @Min(1) int count) {
    }

    private final DlqService service;

    public DlqController(DlqService service) {
        this.service = service;
    }

    @GetMapping("/{topic}")
    @PreAuthorize("hasRole('OPS')")
    public DlqStats stats(@PathVariable String topic) {
        return service.stats(topic);
    }

    @GetMapping("/{topic}/messages")
    @PreAuthorize("hasRole('OPS')")
    public List<DlqRecord> messages(@PathVariable String topic, @RequestParam(defaultValue = "0") int partition,
                                    @RequestParam(defaultValue = "0") long fromOffset,
                                    @RequestParam(defaultValue = "20") int limit) {
        return service.peek(topic, partition, fromOffset, limit);
    }

    @PostMapping("/{topic}/replay")
    @PreAuthorize("hasRole('OPS')")
    public ReplayResult replay(@PathVariable String topic, @Valid @RequestBody ReplayRequest request,
                               Authentication caller) {
        return service.replay(topic, request.partition(), request.fromOffset(), request.count(), caller.getName());
    }
}
