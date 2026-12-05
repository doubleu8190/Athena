package com.athena.auth.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.athena.web.DomainException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.http.HttpStatus;

class LoginRateLimiterTest {

    private static class MutableClock extends Clock {
        private Instant now;

        MutableClock(Instant initial) {
            this.now = initial;
        }

        void advanceSeconds(long seconds) {
            this.now = this.now.plusSeconds(seconds);
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }
    }

    @Test
    void inMemoryLimiter_enforcesLimitResetsAndExpiresWindows() {
        MutableClock clock = new MutableClock(Instant.parse("2026-12-05T10:00:00Z"));
        LoginRateLimiter limiter = new LoginRateLimiter(null, false, clock);

        assertThat(limiter.consume("k1", 2, Duration.ofSeconds(60))).isTrue();
        assertThat(limiter.consume("k1", 2, Duration.ofSeconds(60))).isTrue();
        assertThat(limiter.consume("k1", 2, Duration.ofSeconds(60))).isFalse();

        // Reset clears window
        limiter.reset("k1");
        assertThat(limiter.consume("k1", 2, Duration.ofSeconds(60))).isTrue();
        assertThat(limiter.consume("k1", 2, Duration.ofSeconds(60))).isTrue();
        assertThat(limiter.consume("k1", 2, Duration.ofSeconds(60))).isFalse();

        // Advance past window expires counter
        clock.advanceSeconds(61);
        assertThat(limiter.consume("k1", 2, Duration.ofSeconds(60))).isTrue();
    }

    @Test
    void productionWithoutRedis_throws503() {
        Clock clock = Clock.fixed(Instant.parse("2026-12-05T10:00:00Z"), ZoneOffset.UTC);
        LoginRateLimiter limiter = new LoginRateLimiter(null, true, clock);

        assertThatThrownBy(() -> limiter.consume("k1", 5, Duration.ofMinutes(1)))
                .isInstanceOf(DomainException.class)
                .hasMessage("rate_limit_unavailable")
                .extracting(e -> ((DomainException) e).getStatus())
                .isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
    }

    @Test
    @SuppressWarnings("unchecked")
    void redisLimiter_executesScriptResetsAndHandlesErrors() {
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        Clock clock = Clock.fixed(Instant.parse("2026-12-05T10:00:00Z"), ZoneOffset.UTC);
        LoginRateLimiter limiter = new LoginRateLimiter(redis, true, clock);

        when(redis.execute(any(RedisScript.class), eq(List.of("athena:rl:k1")), eq("60000"), eq("5")))
                .thenReturn(1L)
                .thenReturn(0L);
        assertThat(limiter.consume("k1", 5, Duration.ofSeconds(60))).isTrue();
        assertThat(limiter.consume("k1", 5, Duration.ofSeconds(60))).isFalse();

        limiter.reset("k1");
        verify(redis).delete("athena:rl:k1");

        when(redis.execute(any(RedisScript.class), any(List.class), any(), any()))
                .thenThrow(new QueryTimeoutException("redis down"));
        assertThatThrownBy(() -> limiter.consume("k1", 5, Duration.ofSeconds(60)))
                .isInstanceOf(DomainException.class)
                .hasMessage("rate_limit_unavailable");

        when(redis.delete("athena:rl:k1")).thenThrow(new IllegalStateException("closed"));
        assertThatThrownBy(() -> limiter.reset("k1"))
                .isInstanceOf(DomainException.class)
                .hasMessage("rate_limit_unavailable");
    }
}
