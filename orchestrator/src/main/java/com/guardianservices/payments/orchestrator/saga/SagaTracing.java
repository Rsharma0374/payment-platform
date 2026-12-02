package com.guardianservices.payments.orchestrator.saga;

import io.opentelemetry.api.OpenTelemetry;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.api.trace.Tracer;
import java.time.Instant;
import java.util.UUID;
import org.springframework.stereotype.Component;

/**
 * One span per saga step, {@code saga.step.<name>}, covering command issued until its reply. The span starts at the
 * step's persisted {@code started_at}, so it is correct even when the reply is handled by another instance after a
 * restart; it joins the trace of the reply message when the OpenTelemetry agent is attached, and is a no-op otherwise.
 */
@Component
public class SagaTracing {

    private final Tracer tracer;

    public SagaTracing(OpenTelemetry telemetry) {
        this.tracer = telemetry.getTracer("com.guardianservices.payments.orchestrator");
    }

    public void stepFinished(SagaStep step, UUID sagaId, UUID transferId, Instant startedAt, String outcome) {
        Span span = tracer.spanBuilder("saga.step." + step.name()).setStartTimestamp(startedAt)
                .setAttribute("saga.id", sagaId.toString()).setAttribute("transfer.id", transferId.toString())
                .setAttribute("saga.step", step.name()).setAttribute("saga.step.outcome", outcome).startSpan();
        if (!"COMPLETED".equals(outcome)) {
            span.setStatus(StatusCode.ERROR, outcome);
        }
        span.end();
    }
}
