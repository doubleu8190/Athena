package com.athena.auth.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.fail;

import com.athena.config.AthenaProperties;
import com.athena.web.DomainException;
import java.io.IOException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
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

class LoginRateLimiterTest {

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
    void inMemoryLimiter_enforcesLimitResetsExpiresAndExposesState() {
        MutableClock clock = new MutableClock(Instant.parse("2026-12-05T10:00:00Z"));
        LoginRateLimiter limiter = new LoginRateLimiter(null, false, clock);

        assertThat(limiter.isRedisBacked()).isFalse();
        assertThat(limiter.inMemoryWindowCount()).isZero();

        assertThat(limiter.consume("k1", 2, Duration.ofSeconds(60))).isTrue();
        assertThat(limiter.inMemoryWindowCount()).isEqualTo(1);
        assertThat(limiter.consume("k1", 2, Duration.ofSeconds(60))).isTrue();
        assertThat(limiter.consume("k1", 2, Duration.ofSeconds(60))).isFalse();

        // Reset clears window
        limiter.reset("k1");
        assertThat(limiter.inMemoryWindowCount()).isZero();
        assertThat(limiter.consume("k1", 2, Duration.ofSeconds(60))).isTrue();
        assertThat(limiter.consume("k1", 2, Duration.ofSeconds(60))).isTrue();
        assertThat(limiter.consume("k1", 2, Duration.ofSeconds(60))).isFalse();

        // Advance past window expires counter
        clock.advanceSeconds(61);
        assertThat(limiter.consume("k1", 2, Duration.ofSeconds(60))).isTrue();
        assertThat(limiter.inMemoryWindowCount()).isEqualTo(1);
    }

    @Test
    void productionWithoutRedis_throws503() {
        Clock clock = Clock.fixed(Instant.parse("2026-12-05T10:00:00Z"), ZoneOffset.UTC);
        LoginRateLimiter limiter = new LoginRateLimiter(null, true, clock);

        assertThat(limiter.isRedisBacked()).isFalse();
        assertThatThrownBy(() -> limiter.consume("k1", 5, Duration.ofMinutes(1)))
                .isInstanceOf(DomainException.class)
                .hasMessage("rate_limit_unavailable")
                .extracting(e -> ((DomainException) e).getStatus())
                .isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
    }

    @Test
    void redisLimiter_withUnreachableRedisFailsSafeWith503() {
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
            LoginRateLimiter limiter = new LoginRateLimiter(redis, true, clock);
            assertThat(limiter.isRedisBacked()).isTrue();

            assertThatThrownBy(() -> limiter.consume("unreachable_k1", 5, Duration.ofSeconds(60)))
                    .isInstanceOf(DomainException.class)
                    .hasMessage("rate_limit_unavailable")
                    .extracting(e -> ((DomainException) e).getStatus())
                    .isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);

            assertThatThrownBy(() -> limiter.reset("unreachable_k1"))
                    .isInstanceOf(DomainException.class)
                    .hasMessage("rate_limit_unavailable")
                    .extracting(e -> ((DomainException) e).getStatus())
                    .isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
        } finally {
            factory.destroy();
        }
    }

    @Test
    void redisLimiter_enforcesLimitAndResetsAgainstRealRedis() throws Exception {
        withRealRedis(
                redis -> {
                    Clock clock = Clock.fixed(Instant.parse("2026-12-05T10:00:00Z"), ZoneOffset.UTC);
                    LoginRateLimiter limiter = new LoginRateLimiter(redis, true, clock);
                    String key = "it:rl:" + UUID.randomUUID();
                    try {
                        assertThat(limiter.isRedisBacked()).isTrue();
                        assertThat(limiter.consume(key, 2, Duration.ofSeconds(30))).isTrue();
                        assertThat(limiter.consume(key, 2, Duration.ofSeconds(30))).isTrue();
                        assertThat(limiter.consume(key, 2, Duration.ofSeconds(30))).isFalse();

                        limiter.reset(key);
                        assertThat(limiter.consume(key, 2, Duration.ofSeconds(30))).isTrue();
                    } finally {
                        limiter.reset(key);
                    }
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
        java.net.URI uri = java.net.URI.create(url.trim());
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
