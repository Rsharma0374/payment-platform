package com.guardianservices.payments.ledger.support;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.guardianservices.payments.common.events.EventEnvelope;
import com.guardianservices.payments.common.events.Topics;
import com.guardianservices.payments.common.ids.Ids;
import com.guardianservices.payments.ledger.account.AccountRow;
import com.guardianservices.payments.ledger.account.AccountType;
import com.guardianservices.payments.ledger.account.repository.AccountRepository;
import com.guardianservices.payments.ledger.commands.LedgerCommandProcessor;
import com.guardianservices.payments.ledger.journal.JournalKind;
import com.guardianservices.payments.ledger.journal.JournalService;
import com.guardianservices.payments.ledger.journal.PostingLine;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ThreadLocalRandom;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.support.TransactionTemplate;

/** Boots the ledger against real Postgres (as ledger_svc). Kafka is not used: commands are fed directly. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.MOCK, properties = {
        "spring.kafka.bootstrap-servers=localhost:1",
        "spring.kafka.producer.properties.max.block.ms=500",
        "spring.kafka.listener.auto-startup=false",
        "payments.outbox.poll-interval=1h"})
@AutoConfigureMockMvc
public abstract class LedgerIntegrationTest {

    protected static final String CCY = "INR";
    private static final String SUSPENSE = "ACC-800000";

    @Autowired protected JdbcTemplate jdbc;
    @Autowired protected ObjectMapper mapper;
    @Autowired protected AccountRepository accounts;
    @Autowired protected JournalService journal;
    @Autowired protected TransactionTemplate tx;
    @Autowired protected LedgerCommandProcessor processor;

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) {
        TestDatabase.register(registry);
    }

    protected String newAccountId() {
        return "ACC-" + ThreadLocalRandom.current().nextLong(10_000_000L, 99_999_999L);
    }

    /** A CUSTOMER account owned by {@code owner}, funded through a real balanced journal entry. */
    protected String customer(String owner, long balance) {
        String id = newAccountId();
        accounts.insert(id, owner, CCY, AccountType.CUSTOMER);
        if (balance > 0) {
            fund(id, balance);
        }
        return id;
    }

    protected String customer(long balance) {
        return customer("owner-" + Ids.newId(), balance);
    }

    protected void fund(String accountId, long amount) {
        accounts.insert(SUSPENSE, "system:funding", CCY, AccountType.SUSPENSE);
        tx.executeWithoutResult(s -> journal.post(Ids.newId(), null, JournalKind.ADJUSTMENT, null, "test funding",
                "test", List.of(PostingLine.debit(SUSPENSE, amount, CCY), PostingLine.credit(accountId, amount, CCY)),
                Map.of()));
    }

    protected AccountRow account(String id) {
        return accounts.find(id).orElseThrow();
    }

    protected String transferId() {
        return "T-" + Ids.newId();
    }

    protected EventEnvelope command(String type, String transferId, Map<String, ?> payload) {
        return new EventEnvelope(Ids.newId(), type, 1, Instant.now(), "corr-" + transferId, null, "saga-" + transferId,
                transferId, "orchestrator", mapper.valueToTree(payload));
    }

    protected Map<String, ?> accountAmount(String accountId, long amount) {
        return Map.of("accountId", accountId, "amountMinor", amount, "currency", CCY);
    }

    /** Sends the command through the real processor and returns the reply it produced. */
    protected EventEnvelope send(String type, String transferId, Map<String, ?> payload) {
        processor.process(command(type, transferId, payload));
        List<EventEnvelope> all = replies(transferId);
        return all.get(all.size() - 1);
    }

    protected List<EventEnvelope> replies(String transferId) {
        return jdbc.queryForList("SELECT payload::text FROM outbox WHERE key = ? AND topic = ? ORDER BY id",
                String.class, transferId, Topics.SAGA_REPLIES).stream().map(this::envelope).toList();
    }

    protected EventEnvelope envelope(String json) {
        try {
            return mapper.readValue(json, EventEnvelope.class);
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    protected static String reason(EventEnvelope reply) {
        JsonNode r = reply.payload().get("reason");
        return r == null ? null : r.asText();
    }

    protected int entryCount(String transferId) {
        Integer n = jdbc.queryForObject("SELECT count(*) FROM journal_entries WHERE transfer_id = ?",
                Integer.class, transferId);
        return n == null ? 0 : n;
    }
}
