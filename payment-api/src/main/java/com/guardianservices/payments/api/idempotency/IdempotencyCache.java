package com.guardianservices.payments.api.idempotency;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.guardianservices.payments.api.config.IdempotencyProperties;
import io.github.resilience4j.circuitbreaker.CallNotPermittedException;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import java.util.Optional;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

/**
 * Redis fast path for idempotent replays (ARCHITECTURE section 8). Postgres is the source of truth: every
 * failure here is swallowed and the caller falls back to the database.
 */
@Slf4j
@Component
public class IdempotencyCache {

    record Entry(String hash, int status, String body) {
    }

    private final StringRedisTemplate redis;
    private final ObjectMapper mapper;
    private final IdempotencyProperties props;
    private final CircuitBreaker breaker;

    public IdempotencyCache(StringRedisTemplate redis, ObjectMapper mapper, IdempotencyProperties props,
                            CircuitBreakerRegistry breakers) {
        this.redis = redis;
        this.mapper = mapper;
        this.props = props;
        this.breaker = breakers.circuitBreaker("redis-idempotency");
    }

    static String redisKey(String product, String user, String key) {
        return "idem:" + product + ":" + user + ":" + key;
    }

    /**
     * Redis calls go through a circuit breaker: after repeated failures the breaker opens and requests stop paying for
     * a dead cache (each call would otherwise wait out the Redis timeout) until a probe succeeds again.
     */
    Optional<Entry> get(String product, String user, String key) {
        Optional<String> json;
        try {
            // a miss is a null from Redis; carry it as an Optional so the breaker's generic supplier never returns null
            json = breaker.executeSupplier(() -> Optional.ofNullable(redis.opsForValue().get(redisKey(product, user, key))));
        } catch (CallNotPermittedException e) {
            return Optional.empty();                                   // breaker open: go straight to the database
        } catch (RuntimeException e) {
            log.debug("Idempotency cache unavailable, using database: {}", e.toString());
            return Optional.empty();
        }
        try {
            return json.isEmpty() ? Optional.empty() : Optional.of(mapper.readValue(json.get(), Entry.class));
        } catch (JsonProcessingException e) {
            log.debug("Corrupt idempotency cache entry ignored: {}", e.toString());
            return Optional.empty();                                   // bad data is not a Redis failure
        }
    }

    void put(String product, String user, String key, String hash, int status, String body) {
        try {
            String value = mapper.writeValueAsString(new Entry(hash, status, body));
            breaker.executeRunnable(() -> redis.opsForValue().set(redisKey(product, user, key), value, props.ttl()));
        } catch (CallNotPermittedException e) {
            log.trace("Idempotency cache write skipped: breaker open");
        } catch (JsonProcessingException | RuntimeException e) {
            log.debug("Idempotency cache write skipped: {}", e.toString());
        }
    }
}
