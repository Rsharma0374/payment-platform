package com.guardianservices.payments.api.config;

import com.guardianservices.payments.common.errors.ErrorCode;
import com.guardianservices.payments.common.errors.ProblemDetailsAdvice;
import io.github.resilience4j.bulkhead.BulkheadFullException;
import lombok.extern.slf4j.Slf4j;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

/** A full bulkhead sheds load with 503 + Retry-After instead of queueing requests until the service falls over. */
@Slf4j
@RestControllerAdvice
@Order(Ordered.HIGHEST_PRECEDENCE)
public class ResilienceAdvice {

    @ExceptionHandler(BulkheadFullException.class)
    public ResponseEntity<ProblemDetail> handleFull(BulkheadFullException ex) {
        log.warn("Bulkhead full, shedding load: {}", ex.getMessage());
        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).header(HttpHeaders.RETRY_AFTER, "1")
                .body(ProblemDetailsAdvice.problem(ErrorCode.OVERLOADED, "The service is at capacity; retry shortly"));
    }
}
