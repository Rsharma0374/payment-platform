package com.guardianservices.payments.orchestrator.saga.repository;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.guardianservices.payments.orchestrator.saga.SagaRow;
import com.guardianservices.payments.orchestrator.saga.SagaStatus;
import com.guardianservices.payments.orchestrator.saga.SagaStep;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
public class SagaRepository {

    private final JdbcClient jdbc;
    private final ObjectMapper mapper;
    private final RowMapper<SagaRow> rowMapper;

    public SagaRepository(JdbcClient jdbc, ObjectMapper mapper) {
        this.jdbc = jdbc;
        this.mapper = mapper;
        this.rowMapper = (rs, i) -> {
            OffsetDateTime sent = rs.getObject("last_command_sent_at", OffsetDateTime.class);
            return new SagaRow(rs.getObject("saga_id", UUID.class), rs.getObject("transfer_id", UUID.class),
                    SagaStep.valueOf(rs.getString("current_step")), SagaStatus.valueOf(rs.getString("status")),
                    rs.getObject("last_command_id", UUID.class), sent == null ? null : sent.toInstant(),
                    rs.getInt("attempts"), rs.getString("correlation_id"), rs.getString("failure_reason"),
                    readTree(rs.getString("context")));
        };
    }

    private JsonNode readTree(String json) {
        try {
            return mapper.readTree(json);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Corrupt saga context", e);
        }
    }

    /** @return false if a saga already exists for the transfer */
    public boolean insert(SagaRow s) {
        return jdbc.sql("INSERT INTO sagas (saga_id, transfer_id, current_step, status, attempts, correlation_id, "
                        + "context) VALUES (:id, :t, :step, :st, 0, :corr, CAST(:ctx AS jsonb)) "
                        + "ON CONFLICT (transfer_id) DO NOTHING")
                .param("id", s.sagaId()).param("t", s.transferId()).param("step", s.step().name())
                .param("st", s.status().name()).param("corr", s.correlationId()).param("ctx", s.context().toString())
                .update() == 1;
    }

    public Optional<SagaRow> findByTransferForUpdate(UUID transferId) {
        return jdbc.sql("SELECT * FROM sagas WHERE transfer_id = :t FOR UPDATE").param("t", transferId)
                .query(rowMapper).optional();
    }

    public Optional<SagaRow> findByTransfer(UUID transferId) {
        return jdbc.sql("SELECT * FROM sagas WHERE transfer_id = :t").param("t", transferId)
                .query(rowMapper).optional();
    }

    /** Records a newly issued command: the saga now waits for its reply. */
    public void recordCommand(UUID sagaId, SagaStep step, SagaStatus status, UUID commandId, int attempts) {
        jdbc.sql("UPDATE sagas SET current_step = :step, status = :st, last_command_id = :c, "
                        + "last_command_sent_at = now(), attempts = :a, version = version + 1, updated_at = now() "
                        + "WHERE saga_id = :id")
                .param("step", step.name()).param("st", status.name()).param("c", commandId).param("a", attempts)
                .param("id", sagaId).update();
    }

    /** Changes state without issuing a command (pause, failure, completion). */
    public void transition(UUID sagaId, SagaStep step, SagaStatus status, String failureReason) {
        jdbc.sql("UPDATE sagas SET current_step = :step, status = :st, failure_reason = COALESCE(:r, failure_reason), "
                        + "version = version + 1, updated_at = now() WHERE saga_id = :id")
                .param("step", step.name()).param("st", status.name()).param("r", failureReason)
                .param("id", sagaId).update();
    }

    public void setFailureReason(UUID sagaId, String reason) {
        jdbc.sql("UPDATE sagas SET failure_reason = :r, updated_at = now() WHERE saga_id = :id")
                .param("r", reason).param("id", sagaId).update();
    }

    /** Marks the command re-sent (sweeper): resets the no-reply timer. */
    public void touchCommand(UUID sagaId) {
        jdbc.sql("UPDATE sagas SET last_command_sent_at = now(), version = version + 1, updated_at = now() "
                + "WHERE saga_id = :id").param("id", sagaId).update();
    }

    public void insertStep(UUID sagaId, SagaStep step, UUID commandId, String commandJson) {
        jdbc.sql("INSERT INTO saga_steps (saga_id, step, direction, status, command_id, detail) "
                        + "VALUES (:s, :step, :dir, 'SENT', :c, CAST(:d AS jsonb))")
                .param("s", sagaId).param("step", step.name())
                .param("dir", step.isCompensation() ? "COMPENSATION" : "FORWARD").param("c", commandId)
                .param("d", commandJson).update();
    }

    /** When a step started, how long it took and whether it had been parked (HELD) before this final outcome. */
    public record StepFinish(Instant startedAt, Duration took, boolean wasHeld) {
    }

    /**
     * Records the outcome of a step. A HELD step (fraud hold) is finished a second time when the human decision
     * arrives, so its final row shows the real outcome. The caller holds the saga row lock, so there is no race.
     */
    public Optional<StepFinish> finishStep(UUID commandId, String status) {
        Optional<String> previous = jdbc.sql("SELECT status FROM saga_steps WHERE command_id = :c")
                .param("c", commandId).query(String.class).optional();
        if (previous.isEmpty() || !(previous.get().equals("SENT") || previous.get().equals("HELD"))) {
            return Optional.empty();
        }
        boolean wasHeld = previous.get().equals("HELD");
        return Optional.of(jdbc.sql("UPDATE saga_steps SET status = :s, completed_at = now() WHERE command_id = :c "
                        + "RETURNING started_at, (EXTRACT(EPOCH FROM (now() - started_at)) * 1000000)::bigint AS micros")
                .param("s", status).param("c", commandId)
                .query((rs, n) -> new StepFinish(rs.getTimestamp("started_at").toInstant(),
                        Duration.ofNanos(rs.getLong("micros") * 1000), wasHeld)).single());
    }

    public Optional<String> commandJson(UUID commandId) {
        return jdbc.sql("SELECT detail::text FROM saga_steps WHERE command_id = :c").param("c", commandId)
                .query(String.class).optional();
    }

    /** Sagas waiting on a reply for longer than {@code cutoff}, locked so concurrent sweepers do not double-send. */
    public List<SagaRow> lockStuck(Instant cutoff, int limit) {
        return jdbc.sql("SELECT * FROM sagas WHERE status IN ('RUNNING', 'COMPENSATING') "
                        + "AND last_command_id IS NOT NULL AND last_command_sent_at < :cutoff "
                        + "ORDER BY last_command_sent_at LIMIT :n FOR UPDATE SKIP LOCKED")
                .param("cutoff", OffsetDateTime.ofInstant(cutoff, ZoneOffset.UTC)).param("n", limit)
                .query(rowMapper).list();
    }

    public long countActive() {
        return jdbc.sql("SELECT count(*) FROM sagas WHERE status IN ('RUNNING', 'PAUSED', 'COMPENSATING')")
                .query(Long.class).single();
    }
}
