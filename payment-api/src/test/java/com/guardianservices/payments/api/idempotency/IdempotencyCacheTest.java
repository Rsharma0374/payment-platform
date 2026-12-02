package com.guardianservices.payments.api.idempotency;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.guardianservices.payments.api.config.IdempotencyProperties;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import java.time.Duration;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

class IdempotencyCacheTest {

    @SuppressWarnings("unchecked")
    private final ValueOperations<String, String> ops = mock(ValueOperations.class);
    private final StringRedisTemplate redis = mock(StringRedisTemplate.class);
    private final IdempotencyCache cache =
            new IdempotencyCache(redis, new ObjectMapper(), new IdempotencyProperties(Duration.ofHours(24)),
                    CircuitBreakerRegistry.ofDefaults());

    @Test
    void aRedisOutageDegradesToADatabaseLookupInsteadOfFailingTheRequest() {
        when(redis.opsForValue()).thenReturn(ops);
        when(ops.get("idem:payments:u:k")).thenThrow(new RedisConnectionFailureException("down"));

        assertThat(cache.get("payments", "u", "k")).isEmpty();
        cache.put("payments", "u", "k", "hash", 202, "{}");        // must not throw either
    }

    @Test
    void aCorruptCacheEntryIsTreatedAsAMiss() {
        when(redis.opsForValue()).thenReturn(ops);
        when(ops.get("idem:payments:u:k")).thenReturn("{not json");
        assertThat(cache.get("payments", "u", "k")).isEmpty();
    }

    @Test
    void keysAreScopedByProductAndUser() {
        assertThat(IdempotencyCache.redisKey("payments", "alice", "k")).isEqualTo("idem:payments:alice:k");
        assertThat(IdempotencyCache.redisKey("payments", "bob", "k")).isNotEqualTo(
                IdempotencyCache.redisKey("payments", "alice", "k"));
    }

    // ---------------------------------------------------------------- circuit breaker (ARCHITECTURE section 14)

    private CircuitBreakerRegistry fastBreakers() {
        return CircuitBreakerRegistry.of(io.github.resilience4j.circuitbreaker.CircuitBreakerConfig.custom()
                .slidingWindowSize(4).minimumNumberOfCalls(4).failureRateThreshold(50)
                .waitDurationInOpenState(Duration.ofMillis(150)).permittedNumberOfCallsInHalfOpenState(1)
                .automaticTransitionFromOpenToHalfOpenEnabled(true).build());
    }

    private IdempotencyCache cacheWith(CircuitBreakerRegistry breakers) {
        return new IdempotencyCache(redis, new ObjectMapper(), new IdempotencyProperties(Duration.ofHours(24)), breakers);
    }

    @Test
    void aDeadRedisOpensTheBreakerSoRequestsStopPayingForIt() throws Exception {
        CircuitBreakerRegistry breakers = fastBreakers();
        IdempotencyCache cache = cacheWith(breakers);
        when(redis.opsForValue()).thenReturn(ops);
        when(ops.get("idem:payments:u:k")).thenThrow(new RedisConnectionFailureException("down"));

        for (int i = 0; i < 4; i++) {
            assertThat(cache.get("payments", "u", "k")).isEmpty();
        }
        var breaker = breakers.circuitBreaker("redis-idempotency");
        assertThat(breaker.getState()).isEqualTo(io.github.resilience4j.circuitbreaker.CircuitBreaker.State.OPEN);

        // open: further reads and writes do not touch Redis at all
        for (int i = 0; i < 20; i++) {
            assertThat(cache.get("payments", "u", "k")).isEmpty();
            cache.put("payments", "u", "k", "h", 202, "{}");
        }
        org.mockito.Mockito.verify(ops, org.mockito.Mockito.times(4)).get("idem:payments:u:k");
        org.mockito.Mockito.verify(ops, org.mockito.Mockito.never()).set(org.mockito.ArgumentMatchers.anyString(),
                org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.any(Duration.class));
        assertThat(breaker.getMetrics().getNumberOfNotPermittedCalls()).isGreaterThanOrEqualTo(20);
    }

    @Test
    void theBreakerProbesAgainAndClosesWhenRedisRecovers() throws Exception {
        CircuitBreakerRegistry breakers = fastBreakers();
        IdempotencyCache cache = cacheWith(breakers);
        when(redis.opsForValue()).thenReturn(ops);
        when(ops.get("idem:payments:u:k")).thenThrow(new RedisConnectionFailureException("down"));
        for (int i = 0; i < 4; i++) {
            cache.get("payments", "u", "k");
        }
        var breaker = breakers.circuitBreaker("redis-idempotency");
        assertThat(breaker.getState()).isEqualTo(io.github.resilience4j.circuitbreaker.CircuitBreaker.State.OPEN);

        Thread.sleep(250);                                                    // wait-duration-in-open-state elapsed
        assertThat(breaker.getState()).isEqualTo(io.github.resilience4j.circuitbreaker.CircuitBreaker.State.HALF_OPEN);
        org.mockito.Mockito.reset(ops);
        when(ops.get("idem:payments:u:k")).thenReturn(null);                  // Redis is back: a clean miss

        assertThat(cache.get("payments", "u", "k")).isEmpty();
        assertThat(breaker.getState()).isEqualTo(io.github.resilience4j.circuitbreaker.CircuitBreaker.State.CLOSED);
        org.mockito.Mockito.verify(ops, org.mockito.Mockito.times(1)).get("idem:payments:u:k");
    }

    @Test
    void aCorruptCacheEntryIsNotCountedAsARedisFailure() {
        CircuitBreakerRegistry breakers = fastBreakers();
        IdempotencyCache cache = cacheWith(breakers);
        when(redis.opsForValue()).thenReturn(ops);
        when(ops.get("idem:payments:u:k")).thenReturn("{not json");
        for (int i = 0; i < 20; i++) {
            assertThat(cache.get("payments", "u", "k")).isEmpty();
        }
        assertThat(breakers.circuitBreaker("redis-idempotency").getState())
                .isEqualTo(io.github.resilience4j.circuitbreaker.CircuitBreaker.State.CLOSED);
    }
}
