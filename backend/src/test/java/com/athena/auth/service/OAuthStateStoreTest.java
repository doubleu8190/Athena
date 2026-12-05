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
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.http.HttpStatus;

class OAuthStateStoreTest {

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
    void validateSafeReturnTo_acceptsRelativePathsAndRejectsUnsafeInputs() {
        assertThat(OAuthStateStore.validateSafeReturnTo(null)).isEqualTo("/");
        assertThat(OAuthStateStore.validateSafeReturnTo("")).isEqualTo("/");
        assertThat(OAuthStateStore.validateSafeReturnTo("/chat/123?tab=files")).isEqualTo("/chat/123?tab=files");

        assertThatThrownBy(() -> OAuthStateStore.validateSafeReturnTo("https://evil.com"))
                .isInstanceOf(DomainException.class)
                .hasMessage("invalid_return_to");
        assertThatThrownBy(() -> OAuthStateStore.validateSafeReturnTo("//evil.com/path"))
                .isInstanceOf(DomainException.class)
                .hasMessage("invalid_return_to");
        assertThatThrownBy(() -> OAuthStateStore.validateSafeReturnTo("/bad\\path"))
                .isInstanceOf(DomainException.class)
                .hasMessage("invalid_return_to");
        assertThatThrownBy(() -> OAuthStateStore.validateSafeReturnTo("/bad\nheader"))
                .isInstanceOf(DomainException.class)
                .hasMessage("invalid_return_to");
        assertThatThrownBy(() -> OAuthStateStore.validateSafeReturnTo("/" + "a".repeat(1025)))
                .isInstanceOf(DomainException.class)
                .hasMessage("invalid_return_to");
        assertThatThrownBy(() -> OAuthStateStore.validateSafeReturnTo("/bad uri with space"))
                .isInstanceOf(DomainException.class)
                .hasMessage("invalid_return_to");
    }

    @Test
    void inMemoryStore_issuesAndConsumesOnceAndHandlesExpiryAndProviderMismatch() {
        MutableClock clock = new MutableClock(Instant.parse("2026-12-05T10:00:00Z"));
        OAuthStateStore store = new OAuthStateStore(null, false, clock);

        String state1 = store.issue("feishu", "/workspace");
        assertThat(state1).isNotBlank();

        // Invalid tokens return null
        assertThat(store.consume(null, "feishu")).isNull();
        assertThat(store.consume("", "feishu")).isNull();
        assertThat(store.consume("a".repeat(257), "feishu")).isNull();
        assertThat(store.consume("has space", "feishu")).isNull();

        // Valid consume returns payload once
        OAuthStateStore.StatePayload payload = store.consume(state1, "feishu");
        assertThat(payload).isNotNull();
        assertThat(payload.provider()).isEqualTo("feishu");
        assertThat(payload.returnTo()).isEqualTo("/workspace");
        assertThat(store.consume(state1, "feishu")).isNull();

        // Provider mismatch returns null
        String state2 = store.issue("feishu", "/");
        assertThat(store.consume(state2, "other")).isNull();

        // Expired state returns null
        String state3 = store.issue("feishu", "/");
        clock.advanceSeconds(301);
        assertThat(store.consume(state3, "feishu")).isNull();
    }

    @Test
    void productionWithoutRedis_failsSafeWith503() {
        Clock clock = Clock.fixed(Instant.parse("2026-12-05T10:00:00Z"), ZoneOffset.UTC);
        OAuthStateStore store = new OAuthStateStore(null, true, clock);

        assertThatThrownBy(() -> store.issue("feishu", "/"))
                .isInstanceOf(DomainException.class)
                .hasMessage("oauth_state_unavailable")
                .extracting(e -> ((DomainException) e).getStatus())
                .isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);

        assertThatThrownBy(() -> store.consume("valid_state_token", "feishu"))
                .isInstanceOf(DomainException.class)
                .hasMessage("oauth_state_unavailable");
    }

    @Test
    @SuppressWarnings("unchecked")
    void redisStore_issuesConsumesAndHandlesRedisErrors() {
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        ValueOperations<String, String> valueOps = mock(ValueOperations.class);
        when(redis.opsForValue()).thenReturn(valueOps);
        Clock clock = Clock.fixed(Instant.parse("2026-12-05T10:00:00Z"), ZoneOffset.UTC);
        OAuthStateStore store = new OAuthStateStore(redis, true, clock);

        String state = store.issue("feishu", "/home");
        verify(valueOps).set(eq("athena:oauth:state:" + state), any(String.class), any());

        when(redis.execute(any(RedisScript.class), eq(List.of("athena:oauth:state:" + state))))
                .thenReturn("{\"provider\":\"feishu\",\"returnTo\":\"/home\"}")
                .thenReturn("{\"provider\":\"other\",\"returnTo\":\"/home\"}")
                .thenReturn("{invalid_json")
                .thenReturn(null);

        OAuthStateStore.StatePayload p = store.consume(state, "feishu");
        assertThat(p).isNotNull();
        assertThat(p.returnTo()).isEqualTo("/home");

        assertThat(store.consume(state, "feishu")).isNull(); // wrong provider
        assertThat(store.consume(state, "feishu")).isNull(); // bad json
        assertThat(store.consume(state, "feishu")).isNull(); // missing

        when(redis.execute(any(RedisScript.class), any(List.class)))
                .thenThrow(new QueryTimeoutException("timeout"));
        assertThatThrownBy(() -> store.consume(state, "feishu"))
                .isInstanceOf(DomainException.class)
                .hasMessage("oauth_state_unavailable");

        when(redis.opsForValue()).thenThrow(new IllegalStateException("down"));
        assertThatThrownBy(() -> store.issue("feishu", "/"))
                .isInstanceOf(DomainException.class)
                .hasMessage("oauth_state_unavailable");
    }
}
