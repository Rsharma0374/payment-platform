package com.guardianservices.payments.common.outbox;

import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * In-transaction de-duplication. Call {@link #firstTime} inside the same DB transaction as the
 * business write: a {@code false} result means the message was already processed.
 */
public class ProcessedMessages {

    /** Dedup tables; each maps to a literal SQL statement (no string-built SQL). */
    public enum Table { COMMANDS, REPLIES, EVENTS }

    private final JdbcTemplate jdbc;

    public ProcessedMessages(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public boolean firstTime(Table table, UUID messageId) {
        int rows = switch (table) {
            case COMMANDS -> jdbc.update(
                    "INSERT INTO processed_commands (command_id, processed_at) VALUES (?, now()) "
                            + "ON CONFLICT DO NOTHING", messageId);
            case REPLIES -> jdbc.update(
                    "INSERT INTO processed_replies (event_id, processed_at) VALUES (?, now()) "
                            + "ON CONFLICT DO NOTHING", messageId);
            case EVENTS -> jdbc.update(
                    "INSERT INTO processed_events (event_id, processed_at) VALUES (?, now()) "
                            + "ON CONFLICT DO NOTHING", messageId);
        };
        return rows == 1;
    }
}
