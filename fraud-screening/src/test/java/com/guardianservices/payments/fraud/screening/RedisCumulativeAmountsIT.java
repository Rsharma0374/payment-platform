package com.guardianservices.payments.fraud.screening;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.guardianservices.payments.fraud.rules.CumulativeAmounts;
import com.guardianservices.payments.fraud.rules.DependencyUnavailableException;
import com.guardianservices.payments.fraud.rules.RedisCumulativeAmounts;
import com.guardianservices.payments.fraud.support.FraudIntegrationTest;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceClientConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;

/** The 24 h cumulative amount as a Redis sorted set (ADR-0008). */
class RedisCumulativeAmountsIT extends FraudIntegrationTest {

    @Autowired CumulativeAmounts amounts;
    @Autowired StringRedisTemplate redis;

    private static final Instant NOW = Instant.now();

    @Test
    void totalsOnlyTheDebtorsOwnTransfers() {
        String a = account();
        String b = account();
        amounts.record(a, "T1", 100, NOW);
        amounts.record(a, "T2", 250, NOW.plusSeconds(5));
        amounts.record(b, "T3", 999, NOW);

        assertThat(amounts.total(a, NOW.plusSeconds(10))).isEqualTo(350);
        assertThat(amounts.total(b, NOW.plusSeconds(10))).isEqualTo(999);
        assertThat(amounts.total(account(), NOW)).isZero();
    }

    @Test
    void recordingTheSameTransferTwiceCountsItOnce() {
        String a = account();
        amounts.record(a, "T1", 100, NOW);
        amounts.record(a, "T1", 100, NOW.plusSeconds(30));     // a replay, later
        amounts.record(a, "T1", 100, NOW.plusSeconds(60));
        assertThat(amounts.total(a, NOW.plusSeconds(61))).isEqualTo(100);
        assertThat(redis.opsForZSet().zCard(RedisCumulativeAmounts_key(a))).isEqualTo(1L);
    }

    @Test
    void entriesOlderThanTwentyFourHoursDropOutOfTheTotalAndAreTrimmed() {
        String a = account();
        amounts.record(a, "OLD", 700, NOW.minus(Duration.ofHours(25)));
        amounts.record(a, "EDGE", 50, NOW.minus(Duration.ofHours(23)).minusSeconds(59));
        amounts.record(a, "NEW", 5, NOW);

        assertThat(amounts.total(a, NOW)).isEqualTo(55);                           // OLD is outside the window
        assertThat(redis.opsForZSet().zCard(RedisCumulativeAmounts_key(a))).isEqualTo(2L);   // and was removed
        // an hour later EDGE has aged out as well
        assertThat(amounts.total(a, NOW.plus(Duration.ofHours(1)))).isEqualTo(5);
    }

    @Test
    void theKeyExpiresSoIdleDebtorsLeaveNothingBehind() {
        String a = account();
        amounts.record(a, "T-" + UUID.randomUUID(), 1, NOW);
        Long ttl = redis.getExpire(RedisCumulativeAmounts_key(a));
        assertThat(ttl).isBetween(24L * 3600, 25L * 3600);
    }

    @Test
    void largeAmountsSumWithoutOverflowingToNonsense() {
        String a = account();
        amounts.record(a, "T1", 4_000_000_000_000L, NOW);
        amounts.record(a, "T2", 4_000_000_000_000L, NOW);
        assertThat(amounts.total(a, NOW)).isEqualTo(8_000_000_000_000L);
    }

    @Test
    void aRedisOutageIsReportedAsAnUnavailableDependencyNotAnApproval() {
        LettuceConnectionFactory dead = new LettuceConnectionFactory(new RedisStandaloneConfiguration("localhost", 1),
                LettuceClientConfiguration.builder().commandTimeout(Duration.ofMillis(200)).build());
        dead.afterPropertiesSet();
        StringRedisTemplate template = new StringRedisTemplate(dead);
        template.afterPropertiesSet();
        RedisCumulativeAmounts broken = new RedisCumulativeAmounts(template);
        try {
            assertThatThrownBy(() -> broken.record("ACC-1", "T", 1, NOW)).isInstanceOf(DependencyUnavailableException.class);
            assertThatThrownBy(() -> broken.total("ACC-1", NOW)).isInstanceOf(DependencyUnavailableException.class);
        } finally {
            dead.destroy();
        }
    }

    private static String RedisCumulativeAmounts_key(String debtor) {
        return "fraud:amount24h:" + debtor;
    }
}
