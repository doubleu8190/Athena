package com.athena.auth.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.fail;

import com.athena.config.AthenaProperties;
import com.athena.web.DomainException;
import java.io.IOException;
import java.net.URI;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.env.PropertySource;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceClientConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpStatus;

class OAuthStateStoreTest {

    private static final String REQUIRE_REDIS_PROPERTY = "athena.it.require-redis";
    private static final String REQUIRE_REDIS_ENV = "ATHENA_IT_REQUIRE_REDIS";

    private static final class MutableClock extends Clock {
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
        assertThat(OAuthStateStore.validateSafeReturnTo("/chat/123?tab=files"))
                .isEqualTo("/chat/123?tab=files");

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
    void inMemoryStore_issuesAndConsumesOnceAndRespectsConfiguredTtlAndProvider() {
        MutableClock clock = new MutableClock(Instant.parse("2026-12-05T10:00:00Z"));
        OAuthStateStore store = new OAuthStateStore(null, false, Duration.ofSeconds(120), clock);

        assertThat(store.isRedisBacked()).isFalse();
        assertThat(store.getStateTtl()).isEqualTo(Duration.ofSeconds(120));
        assertThat(store.inMemoryStateCount()).isZero();

        String state1 = store.issue("feishu", "/workspace");
        assertThat(state1).isNotBlank();
        assertThat(store.inMemoryStateCount()).isEqualTo(1);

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
        assertThat(store.inMemoryStateCount()).isZero();

        // Provider mismatch returns null
        String state2 = store.issue("feishu", "/");
        assertThat(store.consume(state2, "other")).isNull();

        // Expired state returns null according to configured TTL
        String state3 = store.issue("feishu", "/");
        clock.advanceSeconds(121);
        assertThat(store.consume(state3, "feishu")).isNull();
    }

    @Test
    void productionWithoutRedis_failsSafeWith503() {
        Clock clock = Clock.fixed(Instant.parse("2026-12-05T10:00:00Z"), ZoneOffset.UTC);
        OAuthStateStore store = new OAuthStateStore(null, true, Duration.ofSeconds(300), clock);

        assertThat(store.isRedisBacked()).isFalse();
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
    void redisStore_withUnreachableRedisFailsSafeWith503() {
        RedisStandaloneConfiguration config = new RedisStandaloneConfiguration("localhost", 1);
        LettuceClientConfiguration clientConfig =
                LettuceClientConfiguration.builder()
                        .commandTimeout(Duration.ofMillis(300))
                        .shutdownTimeout(Duration.ofMillis(100))
                        .build();
        LettuceConnectionFactory factory = new LettuceConnectionFactory(config, clientConfig);
        factory.afterPropertiesSet();
        try {
            StringRedisTemplate redis = new StringRedisTemplate(factory);
            Clock clock = Clock.fixed(Instant.parse("2026-12-05T10:00:00Z"), ZoneOffset.UTC);
            OAuthStateStore store =
                    new OAuthStateStore(redis, true, Duration.ofSeconds(300), clock);
            assertThat(store.isRedisBacked()).isTrue();

            assertThatThrownBy(() -> store.issue("feishu", "/"))
                    .isInstanceOf(DomainException.class)
                    .hasMessage("oauth_state_unavailable")
                    .extracting(e -> ((DomainException) e).getStatus())
                    .isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);

            assertThatThrownBy(() -> store.consume("valid_state_token", "feishu"))
                    .isInstanceOf(DomainException.class)
                    .hasMessage("oauth_state_unavailable")
                    .extracting(e -> ((DomainException) e).getStatus())
                    .isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
        } finally {
            factory.destroy();
        }
    }

    @Test
    void redisStore_issuesConsumesOnceAndHandlesCorruptedPayloadAgainstRealRedis()
            throws Exception {
        withRealRedis(
                redis -> {
                    Clock clock = Clock.fixed(Instant.parse("2026-12-05T10:00:00Z"), ZoneOffset.UTC);
                    OAuthStateStore store =
                            new OAuthStateStore(redis, true, Duration.ofSeconds(60), clock);
                    assertThat(store.isRedisBacked()).isTrue();

                    String state = store.issue("feishu", "/home");
                    OAuthStateStore.StatePayload payload = store.consume(state, "feishu");
                    assertThat(payload).isNotNull();
                    assertThat(payload.provider()).isEqualTo("feishu");
                    assertThat(payload.returnTo()).isEqualTo("/home");
                    assertThat(store.consume(state, "feishu")).isNull();

                    String otherProviderState = store.issue("feishu", "/home");
                    assertThat(store.consume(otherProviderState, "other")).isNull();

                    String badJsonToken = "it_bad_json_token";
                    redis.opsForValue()
                            .set(
                                    "athena:oauth:state:" + badJsonToken,
                                    "{invalid_json",
                                    Duration.ofSeconds(30));
                    assertThat(store.consume(badJsonToken, "feishu")).isNull();
                });
    }

    @FunctionalInterface
    private interface RedisAction {
        void run(StringRedisTemplate redis) throws Exception;
    }

    private static void withRealRedis(RedisAction action) throws Exception {
        AthenaProperties props = loadAthenaProperties();
        String url = props.getRedis() != null ? props.getRedis().getUrl() : null;
        RedisStandaloneConfiguration config = parseRedisUrl(url);
        LettuceClientConfiguration clientConfig =
                LettuceClientConfiguration.builder()
                        .commandTimeout(Duration.ofSeconds(2))
                        .shutdownTimeout(Duration.ofMillis(200))
                        .build();
        LettuceConnectionFactory factory = new LettuceConnectionFactory(config, clientConfig);
        factory.afterPropertiesSet();
        try {
            StringRedisTemplate redis = new StringRedisTemplate(factory);
            try {
                String pong = redis.getConnectionFactory().getConnection().ping();
                assertThat(pong).isNotBlank();
            } catch (Exception e) {
                if (isRedisRequired()) {
                    fail("Redis is required for integration tests: " + e.getMessage(), e);
                }
                Assumptions.assumeTrue(false, "Redis unavailable: " + e.getMessage());
                return;
            }
            action.run(redis);
        } finally {
            factory.destroy();
        }
    }

    private static RedisStandaloneConfiguration parseRedisUrl(String url) {
        if (url == null || url.isBlank()) {
            return new RedisStandaloneConfiguration("localhost", 6379);
        }
        URI uri = URI.create(url.trim());
        String host = uri.getHost() != null ? uri.getHost() : "localhost";
        int port = uri.getPort() > 0 ? uri.getPort() : 6379;
        RedisStandaloneConfiguration cfg = new RedisStandaloneConfiguration(host, port);
        if (uri.getUserInfo() != null && uri.getUserInfo().contains(":")) {
            String password = uri.getUserInfo().substring(uri.getUserInfo().indexOf(':') + 1);
            if (!password.isEmpty()) {
                cfg.setPassword(password);
            }
        }
        return cfg;
    }

    private static AthenaProperties loadAthenaProperties() throws IOException {
        StandardEnvironment env = new StandardEnvironment();
        List<PropertySource<?>> yamlSources =
                new YamlPropertySourceLoader()
                        .load("application.yml", new ClassPathResource("application.yml"));
        for (PropertySource<?> source : yamlSources) {
            env.getPropertySources().addLast(source);
        }
        return Binder.get(env)
                .bind("athena", AthenaProperties.class)
                .orElseGet(AthenaProperties::new);
    }

    private static boolean isRedisRequired() {
        return Boolean.parseBoolean(System.getProperty(REQUIRE_REDIS_PROPERTY))
                || "true".equalsIgnoreCase(System.getenv(REQUIRE_REDIS_ENV))
                || "true".equalsIgnoreCase(System.getenv("CI"));
    }
}
