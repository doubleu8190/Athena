package com.athena.run.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

import com.athena.config.JacksonConfig;
import com.athena.run.mapper.RunEventMapper;
import com.athena.run.mapper.RunMapper;
import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.extension.spring.MybatisSqlSessionFactoryBean;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceClientConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.listener.ChannelTopic;
import org.springframework.data.redis.listener.RedisMessageListenerContainer;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.annotation.AnnotationTransactionAttributeSource;
import org.springframework.transaction.interceptor.TransactionInterceptor;

/** Opt-in verification against isolated PostgreSQL and Redis, including the production Lua scripts. */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@EnabledIfEnvironmentVariable(named = "ATHENA_EPOCH_TEST_REDIS_URL", matches = ".+")
@EnabledIfEnvironmentVariable(named = "ATHENA_EPOCH_TEST_DATABASE_URL", matches = ".+")
class RunStreamEpochRedisIntegrationTest {
    private LettuceConnectionFactory redisFactory;
    private StringRedisTemplate redis;
    private JdbcTemplate jdbc;
    private RunStreamEpochRegistry registry;
    private RunEventPublisher publisher;
    private final java.util.List<String> keys = new java.util.ArrayList<>();
    private String schema;

    @BeforeAll
    void connect() throws Exception {
        URI redisUri = URI.create(System.getenv("ATHENA_EPOCH_TEST_REDIS_URL"));
        var redisConfig = new RedisStandaloneConfiguration(redisUri.getHost(), redisUri.getPort());
        redisFactory = new LettuceConnectionFactory(redisConfig,
                LettuceClientConfiguration.builder().commandTimeout(Duration.ofSeconds(1)).build());
        redisFactory.afterPropertiesSet();
        redisFactory.start();
        redis = new StringRedisTemplate(redisFactory);

        var dataSource = new DriverManagerDataSource(
                System.getenv("ATHENA_EPOCH_TEST_DATABASE_URL"),
                System.getenv().getOrDefault("ATHENA_EPOCH_TEST_DATABASE_USERNAME", "postgres"),
                System.getenv("ATHENA_EPOCH_TEST_DATABASE_PASSWORD"));
        jdbc = new JdbcTemplate(dataSource);
        schema = "epoch_test_" + UUID.randomUUID().toString().replace("-", "");
        jdbc.execute("CREATE SCHEMA " + schema);
        var connectionProperties = new java.util.Properties();
        connectionProperties.setProperty("currentSchema", schema);
        dataSource.setConnectionProperties(connectionProperties);
        jdbc.execute("CREATE TABLE runs (id TEXT PRIMARY KEY, status TEXT, worker_id TEXT, "
                + "execution_epoch BIGINT, lease_expires_at TIMESTAMPTZ)");

        var factoryBean = new MybatisSqlSessionFactoryBean();
        factoryBean.setDataSource(dataSource);
        factoryBean.setConfiguration(new MybatisConfiguration());
        factoryBean.afterPropertiesSet();
        var factory = factoryBean.getObject();
        factory.getConfiguration().addMapper(RunMapper.class);
        RunMapper mapper = new SqlSessionTemplate(factory).getMapper(RunMapper.class);

        var advice = new TransactionInterceptor();
        advice.setTransactionManager(new DataSourceTransactionManager(dataSource));
        advice.setTransactionAttributeSource(new AnnotationTransactionAttributeSource());
        advice.afterPropertiesSet();
        var proxy = new ProxyFactory(new RunStreamEpochRegistry(mapper, redis, Clock.systemUTC()));
        proxy.setProxyTargetClass(true);
        proxy.addAdvice(advice);
        registry = (RunStreamEpochRegistry) proxy.getProxy();
        publisher = new RunEventPublisher(mapper, mock(RunEventMapper.class), redis,
                JacksonConfig.sharedJsonMapper(), Clock.systemUTC());
    }

    private String run(long epoch) {
        String id = "epoch_validation_" + UUID.randomUUID();
        jdbc.update("INSERT INTO runs VALUES (?, 'running', 'worker-a', ?, CURRENT_TIMESTAMP + INTERVAL '5 minutes')", id, epoch);
        keys.add(RunStreamEpochRegistry.keyForRun(id));
        return id;
    }

    @AfterAll
    void close() {
        try {
            if (redis != null && !keys.isEmpty()) redis.delete(keys);
            if (jdbc != null && schema != null) jdbc.execute("DROP SCHEMA " + schema + " CASCADE");
        } finally {
            if (redisFactory != null) redisFactory.destroy();
        }
    }

    @Test
    void takeoverRejectsOldAndFutureEventsAndKeepsOriginalEpochOnPubSub() throws Exception {
        String id = run(1L);
        BlockingQueue<String> messages = new LinkedBlockingQueue<>();
        var executor = Executors.newSingleThreadExecutor();
        var listener = new RedisMessageListenerContainer();
        listener.setConnectionFactory(redisFactory);
        listener.setTaskExecutor(executor);
        listener.addMessageListener((message, pattern) -> messages.add(
                new String(message.getBody(), StandardCharsets.UTF_8)),
                new ChannelTopic(RunEventPublisher.channelForRun(id)));
        listener.afterPropertiesSet();
        listener.start();
        try {
            assertThat(registry.register(id, "worker-a", 1L)).isTrue();
            assertThat(publisher.publishEphemeral(id, 1L, "text_delta", Map.of("text", "A"))).isTrue();
            var first = JacksonConfig.sharedJsonMapper().readTree(messages.poll(3, TimeUnit.SECONDS));
            assertThat(first.path("execution_epoch").asLong()).isEqualTo(1L);

            jdbc.update("UPDATE runs SET worker_id = 'worker-b', execution_epoch = 2 WHERE id = ?", id);
            assertThat(registry.register(id, "worker-b", 2L)).isTrue();
            for (int i = 0; i < 100; i++) {
                assertThat(publisher.publishEphemeral(id, 1L, "text_delta", Map.of("text", "old"))).isFalse();
            }
            assertThat(publisher.publishEphemeral(id, 3L, "text_delta", Map.of("text", "future"))).isFalse();
            assertThat(publisher.publishEphemeral(id, 2L, "reasoning_delta", Map.of("text", "B", "round_no", 1))).isTrue();
            var next = JacksonConfig.sharedJsonMapper().readTree(messages.poll(3, TimeUnit.SECONDS));
            assertThat(next.path("execution_epoch").asLong()).isEqualTo(2L);
            assertThat(next.path("payload").path("text").asText()).isEqualTo("B");
            assertThat(messages.poll(100, TimeUnit.MILLISECONDS)).isNull();
        } finally {
            listener.destroy();
            executor.shutdownNow();
        }
    }

    @Test
    void missingGateCannotBeCreatedByPublishingOrByAnOldDatabaseOwner() {
        String id = run(1L);
        assertThat(publisher.publishEphemeral(id, 1L, "text_delta", Map.of("text", "missing"))).isFalse();
        assertThat(redis.hasKey(RunStreamEpochRegistry.keyForRun(id))).isFalse();
        assertThat(registry.register(id, "worker-a", 1L)).isTrue();
        jdbc.update("UPDATE runs SET worker_id = 'worker-b', execution_epoch = 2 WHERE id = ?", id);
        redis.delete(RunStreamEpochRegistry.keyForRun(id));
        assertThat(registry.register(id, "worker-a", 1L)).isFalse();
        assertThat(redis.hasKey(RunStreamEpochRegistry.keyForRun(id))).isFalse();
        assertThat(registry.register(id, "worker-b", 2L)).isTrue();
    }

    @Test
    void delayedOldRegistrationRechecksOwnershipAfterTheDatabaseRowLock() throws Exception {
        String id = run(1L);
        try (var connection = jdbc.getDataSource().getConnection();
                var lock = connection.prepareStatement("SELECT id FROM runs WHERE id = ? FOR UPDATE")) {
            connection.setAutoCommit(false);
            lock.setString(1, id);
            try (var row = lock.executeQuery()) {
                assertThat(row.next()).isTrue();
            }
            try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
                var started = new java.util.concurrent.CountDownLatch(1);
                var delayed = executor.submit(() -> {
                    started.countDown();
                    return registry.register(id, "worker-a", 1L);
                });
                assertThat(started.await(1, TimeUnit.SECONDS)).isTrue();
                try (var takeover = connection.prepareStatement(
                        "UPDATE runs SET worker_id = 'worker-b', execution_epoch = 2 WHERE id = ?")) {
                    takeover.setString(1, id);
                    takeover.executeUpdate();
                }
                connection.commit();
                assertThat(delayed.get(3, TimeUnit.SECONDS)).isFalse();
            }
        }
        assertThat(redis.hasKey(RunStreamEpochRegistry.keyForRun(id))).isFalse();
        assertThat(registry.register(id, "worker-b", 2L)).isTrue();
    }

    @Test
    void bigintRegistrationIsMonotonicWithoutLuaFloatingPointRounding() {
        long high = 9_007_199_254_740_993L;
        String id = run(high);
        String key = RunStreamEpochRegistry.keyForRun(id);
        assertThat(registry.register(id, "worker-a", high)).isTrue();
        jdbc.update("UPDATE runs SET execution_epoch = ? WHERE id = ?", high - 1, id);
        assertThat(registry.register(id, "worker-a", high - 1)).isFalse();
        assertThat(redis.opsForValue().get(key)).isEqualTo(Long.toString(high));
        assertThat(publisher.publishEphemeral(id, high - 1, "text_delta", Map.of("text", "old"))).isFalse();
        assertThat(redis.getExpire(key, TimeUnit.SECONDS)).isPositive();
    }

    @Test
    void expiredLeaseAndNonRunningStatusCannotRegister() {
        String id = run(1L);
        jdbc.update("UPDATE runs SET lease_expires_at = CURRENT_TIMESTAMP - INTERVAL '1 second' WHERE id = ?", id);
        assertThat(registry.register(id, "worker-a", 1L)).isFalse();
        jdbc.update("UPDATE runs SET status = 'completed', lease_expires_at = CURRENT_TIMESTAMP + INTERVAL '5 minutes' WHERE id = ?", id);
        assertThat(registry.register(id, "worker-a", 1L)).isFalse();
        assertThat(redis.hasKey(RunStreamEpochRegistry.keyForRun(id))).isFalse();
    }
}
