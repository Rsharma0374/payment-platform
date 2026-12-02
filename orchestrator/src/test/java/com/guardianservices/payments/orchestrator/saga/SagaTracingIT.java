package com.guardianservices.payments.orchestrator.saga;

import static org.assertj.core.api.Assertions.assertThat;

import com.guardianservices.payments.common.events.EventEnvelope;
import com.guardianservices.payments.orchestrator.support.SagaIntegrationTest;
import io.opentelemetry.api.OpenTelemetry;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.sdk.OpenTelemetrySdk;
import io.opentelemetry.sdk.testing.exporter.InMemorySpanExporter;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.data.SpanData;
import io.opentelemetry.sdk.trace.export.SimpleSpanProcessor;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;

@Import(SagaTracingIT.Otel.class)
class SagaTracingIT extends SagaIntegrationTest {

    static final InMemorySpanExporter SPANS = InMemorySpanExporter.create();

    @TestConfiguration
    static class Otel {
        @Bean
        @Primary
        OpenTelemetry testOpenTelemetry() {
            return OpenTelemetrySdk.builder().setTracerProvider(
                    SdkTracerProvider.builder().addSpanProcessor(SimpleSpanProcessor.create(SPANS)).build()).build();
        }
    }

    @BeforeEach
    void clear() {
        SPANS.reset();
    }

    @Test
    void everyFinishedStepEmitsASpanStartedAtTheCommandAndTaggedWithTheSagaAndOutcome() {
        String id = start();
        EventEnvelope hold = lastCommand(id);
        Instant before = Instant.now();
        service.onReply(reply(hold, "FundsHeld"));

        List<SpanData> spans = SPANS.getFinishedSpanItems().stream()
                .filter(s -> s.getName().equals("saga.step.HOLD_FUNDS")).toList();
        assertThat(spans).hasSize(1);
        SpanData span = spans.get(0);
        assertThat(span.getAttributes().get(io.opentelemetry.api.common.AttributeKey.stringKey("transfer.id")))
                .isEqualTo(id);
        assertThat(span.getAttributes().get(io.opentelemetry.api.common.AttributeKey.stringKey("saga.step.outcome")))
                .isEqualTo("COMPLETED");
        assertThat(span.getStatus().getStatusCode()).isNotEqualTo(StatusCode.ERROR);
        // the span covers the step: it began before the reply was handled, not at the moment it ended
        assertThat(Instant.ofEpochSecond(0, span.getStartEpochNanos())).isBefore(before);
    }

    @Test
    void aFailedStepIsAnErrorSpan() {
        String id = start();
        EventEnvelope hold = lastCommand(id);
        service.onReply(failure(hold, "HoldRejected", "INSUFFICIENT_FUNDS"));

        SpanData span = SPANS.getFinishedSpanItems().stream()
                .filter(s -> s.getName().equals("saga.step.HOLD_FUNDS")).findFirst().orElseThrow();
        assertThat(span.getStatus().getStatusCode()).isEqualTo(StatusCode.ERROR);
    }
}
