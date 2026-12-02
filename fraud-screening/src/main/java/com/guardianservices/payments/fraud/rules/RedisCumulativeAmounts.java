package com.guardianservices.payments.fraud.rules;

import java.time.Duration;
import java.time.Instant;
import java.util.Set;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

/**
 * 24 h rolling total in a Redis sorted set per debtor: member {@code transferId|amountMinor}, score = epoch millis.
 * {@code ZADD NX} makes recording idempotent per transfer; entries older than 24 h are trimmed on every read.
 */
@Component
public class RedisCumulativeAmounts implements CumulativeAmounts {

    static final Duration WINDOW = Duration.ofHours(24);
    private static final Duration KEY_TTL = Duration.ofHours(25);

    private final StringRedisTemplate redis;

    public RedisCumulativeAmounts(StringRedisTemplate redis) {
        this.redis = redis;
    }

    static String key(String debtor) {
        return "fraud:amount24h:" + debtor;
    }

    @Override
    public void record(String debtorAccount, String transferId, long amountMinor, Instant now) {
        try {
            redis.opsForZSet().addIfAbsent(key(debtorAccount), transferId + "|" + amountMinor, now.toEpochMilli());
            redis.expire(key(debtorAccount), KEY_TTL);
        } catch (RuntimeException e) {
            throw new DependencyUnavailableException("Redis unavailable while recording the 24h amount", e);
        }
    }

    @Override
    public long total(String debtorAccount, Instant now) {
        try {
            String key = key(debtorAccount);
            redis.opsForZSet().removeRangeByScore(key, Double.NEGATIVE_INFINITY,
                    now.minus(WINDOW).toEpochMilli());
            Set<String> members = redis.opsForZSet().range(key, 0, -1);
            long sum = 0;
            if (members != null) {
                for (String m : members) {
                    sum = Math.addExact(sum, Long.parseLong(m.substring(m.indexOf('|') + 1)));
                }
            }
            return sum;
        } catch (RuntimeException e) {
            throw new DependencyUnavailableException("Redis unavailable while reading the 24h amount", e);
        }
    }
}
