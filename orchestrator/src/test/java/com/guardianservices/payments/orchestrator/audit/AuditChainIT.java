package com.guardianservices.payments.orchestrator.audit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

import com.guardianservices.payments.common.audit.AuditService;
import com.guardianservices.payments.common.audit.AuditVerifier;
import com.guardianservices.payments.orchestrator.support.SagaIntegrationTest;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.support.TransactionTemplate;

/** SEC-08: the orchestrator has the chain too (its human-facing action is the DLQ replay); the runtime role cannot rewrite it. */
class AuditChainIT extends SagaIntegrationTest {

    @Autowired AuditService audit;
    @Autowired AuditVerifier verifier;
    @Autowired TransactionTemplate tx;

    @Test
    void recordedActionsFormAChainThatVerifiesAndTheRuntimeRoleCannotEditIt() {
        tx.executeWithoutResult(s -> {
            audit.record("ops1", "DLQ_REPLAYED", "DLQ", "payments.saga.replies", null,
                    mapper.createObjectNode().put("replayed", 3));
            audit.record("ops2", "DLQ_REPLAYED", "DLQ", "payments.transfer.events", null,
                    mapper.createObjectNode().put("replayed", 1));
        });
        assertThat(jdbc.queryForObject("SELECT count(*) FROM audit_log WHERE action = 'DLQ_REPLAYED'", Integer.class))
                .isGreaterThanOrEqualTo(2);
        AuditVerifier.Result result = verifier.verify();
        assertThat(result.valid()).as(result.reason()).isTrue();

        for (String sql : new String[] {"UPDATE audit_log SET actor = 'mallory'", "DELETE FROM audit_log", "TRUNCATE audit_log"}) {
            assertThat(catchThrowable(() -> jdbc.execute(sql))).as(sql)
                    .hasRootCauseMessage("ERROR: permission denied for table audit_log");
        }
        // and it is not a superuser or owner in disguise
        assertThat(catchThrowable(() -> jdbc.execute("ALTER TABLE audit_log DISABLE TRIGGER ALL"))).isNotNull();
    }
}
