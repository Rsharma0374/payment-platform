package com.guardianservices.payments.api.approval.repository;

import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
public class ApprovalRepository {

    private final JdbcClient jdbc;

    public ApprovalRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public void insert(UUID approvalId, UUID transferId, String checker, String decision, String reason) {
        jdbc.sql("INSERT INTO approvals (approval_id, transfer_id, checker_user_id, decision, reason) "
                        + "VALUES (:id, :t, :c, :d, :r)")
                .param("id", approvalId).param("t", transferId).param("c", checker).param("d", decision)
                .param("r", reason).update();
    }
}
