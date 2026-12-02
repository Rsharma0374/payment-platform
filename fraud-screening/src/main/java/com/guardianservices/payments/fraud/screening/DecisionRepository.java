package com.guardianservices.payments.fraud.screening;

import com.guardianservices.payments.fraud.rules.Hit;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;

@Repository
public class DecisionRepository {

    private final JdbcClient jdbc;
    private final ObjectMapper mapper;

    public DecisionRepository(JdbcClient jdbc, ObjectMapper mapper) {
        this.jdbc = jdbc;
        this.mapper = mapper;
    }

    /** Persists the decision with every rule that fired. */
    public void insert(UUID decisionId, String transferId, String decision, List<Hit> hits) {
        try {
            jdbc.sql("INSERT INTO decisions (decision_id, transfer_id, decision, rules_fired) "
                            + "VALUES (:id, :t, :d, CAST(:r AS jsonb))")
                    .param("id", decisionId).param("t", UUID.fromString(transferId)).param("d", decision)
                    .param("r", mapper.writeValueAsString(hits)).update();
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Cannot serialise decision", e);
        }
    }
}
