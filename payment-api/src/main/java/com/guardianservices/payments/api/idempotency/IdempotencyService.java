package com.guardianservices.payments.api.idempotency;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.guardianservices.payments.common.audit.CanonicalJson;
import com.guardianservices.payments.api.config.IdempotencyProperties;
import com.guardianservices.payments.common.errors.ErrorCode;
import com.guardianservices.payments.common.errors.PaymentsException;
import com.guardianservices.payments.common.security.PaymentsSecurityProperties;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Optional;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * Exact semantics of ARCHITECTURE section 8. The key is claimed with {@code INSERT ... ON CONFLICT DO NOTHING} in the
 * same transaction as the transfer, so a rolled-back request leaves no key behind.
 */
@Service
public class IdempotencyService {

    private final JdbcClient jdbc;
    private final IdempotencyCache cache;
    private final IdempotencyProperties props;
    private final String product;
    private final ObjectMapper mapper;

    public IdempotencyService(JdbcClient jdbc, IdempotencyCache cache, IdempotencyProperties props,
                              PaymentsSecurityProperties security, ObjectMapper mapper) {
        this.mapper = mapper;
        this.jdbc = jdbc;
        this.cache = cache;
        this.props = props;
        this.product = security.product();
    }

    /**
     * @return the stored response to replay, or empty when this request is new and the key is now claimed
     * @throws PaymentsException {@code IDEMPOTENCY_KEY_REUSED} (422) for a different body,
     *                           {@code REQUEST_IN_PROGRESS} (409) when the first request has not finished
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public Optional<StoredResponse> claimOrReplay(String key, String user, String requestHash) {
        Optional<IdempotencyCache.Entry> hit = cache.get(product, user, key);
        if (hit.isPresent()) {
            return Optional.of(replay(hit.get().hash(), requestHash, hit.get().status(), hit.get().body()));
        }
        int claimed = jdbc.sql("INSERT INTO idempotency_keys (key, user_id, product, request_hash) "
                        + "VALUES (:k, :u, :p, :h) ON CONFLICT DO NOTHING")
                .param("k", key).param("u", user).param("p", product).param("h", requestHash).update();
        if (claimed == 1) {
            return Optional.empty();
        }
        record Row(String hash, Integer status, String body) {
        }
        Row row = jdbc.sql("SELECT request_hash, response_status, response_body::text AS body FROM idempotency_keys "
                        + "WHERE key = :k AND user_id = :u AND product = :p")
                .param("k", key).param("u", user).param("p", product)
                .query((rs, i) -> new Row(rs.getString("request_hash"), (Integer) rs.getObject("response_status"),
                        rs.getString("body"))).single();
        // jsonb re-formats text (spacing, key order); restore the canonical form the client originally received
        StoredResponse response = replay(row.hash(), requestHash, row.status(),
                row.body() == null ? null : canonical(row.body()));
        cacheAfterCommit(key, user, requestHash, response);
        return Optional.of(response);
    }

    /** Stores the response against the claimed key; also fills the Redis fast path after commit. */
    @Transactional(propagation = Propagation.MANDATORY)
    public void complete(String key, String user, String requestHash, StoredResponse response) {
        jdbc.sql("UPDATE idempotency_keys SET response_status = :s, response_body = CAST(:b AS jsonb) "
                        + "WHERE key = :k AND user_id = :u AND product = :p")
                .param("s", response.status()).param("b", response.body()).param("k", key).param("u", user)
                .param("p", product).update();
        cacheAfterCommit(key, user, requestHash, response);
    }

    /** Keys expire after the configured TTL (24 h). */
    @Scheduled(fixedDelayString = "${payments.idempotency.purge-interval:1h}")
    @Transactional
    public int purgeExpired() {
        Instant cutoff = Instant.now().minus(props.ttl());
        return jdbc.sql("DELETE FROM idempotency_keys WHERE created_at < :cutoff")
                .param("cutoff", OffsetDateTime.ofInstant(cutoff, ZoneOffset.UTC)).update();
    }

    private StoredResponse replay(String storedHash, String requestHash, Integer status, String body) {
        if (!MessageDigest.isEqual(storedHash.getBytes(StandardCharsets.UTF_8),
                requestHash.getBytes(StandardCharsets.UTF_8))) {
            throw new PaymentsException(ErrorCode.IDEMPOTENCY_KEY_REUSED,
                    "This Idempotency-Key was already used with a different request body");
        }
        if (status == null) {
            throw new PaymentsException(ErrorCode.REQUEST_IN_PROGRESS,
                    "A request with this Idempotency-Key is still being processed");
        }
        return new StoredResponse(status, body);
    }

    private String canonical(String json) {
        try {
            return CanonicalJson.of(mapper.readTree(json));
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Stored idempotent response is not valid JSON", e);
        }
    }

    private void cacheAfterCommit(String key, String user, String hash, StoredResponse response) {
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                cache.put(product, user, key, hash, response.status(), response.body());
            }
        });
    }
}
