package com.guardianservices.payments.ledger.commands;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import com.guardianservices.payments.common.events.EventEnvelope;
import com.guardianservices.payments.ledger.account.OptimisticConflictException;
import com.guardianservices.payments.ledger.config.LedgerProperties;
import org.junit.jupiter.api.Test;

class LedgerCommandProcessorTest {

    private final LedgerCommandService service = mock(LedgerCommandService.class);
    private final LedgerCommandProcessor processor =
            new LedgerCommandProcessor(service, new LedgerProperties(null, null));
    private final EventEnvelope cmd = mock(EventEnvelope.class);

    @Test
    void retriesConflictsThenRejectsCleanlyAfterThreeAttempts() {
        doThrow(new OptimisticConflictException("x")).when(service).handle(any());

        processor.process(cmd);

        verify(service, times(3)).handle(cmd);
        verify(service, times(1)).rejectAfterContention(cmd);
    }

    @Test
    void succeedsAfterTransientConflictWithoutRejecting() {
        doThrow(new OptimisticConflictException("x")).doThrow(new OptimisticConflictException("x"))
                .doNothing().when(service).handle(any());

        processor.process(cmd);

        verify(service, times(3)).handle(cmd);
        verify(service, never()).rejectAfterContention(any());
    }

    @Test
    void nonConflictFailuresPropagateToTheKafkaErrorHandler() {
        doThrow(new IllegalArgumentException("poison")).when(service).handle(any());
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> processor.process(cmd))
                .isInstanceOf(IllegalArgumentException.class);
        verify(service, times(1)).handle(cmd);
        doNothing().when(service).rejectAfterContention(any());
    }
}
