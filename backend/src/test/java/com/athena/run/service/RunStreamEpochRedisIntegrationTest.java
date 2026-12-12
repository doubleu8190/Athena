package com.athena.run.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

import com.athena.config.AthenaProperties;
import com.athena.config.JacksonConfig;
import com.athena.run.mapper.RunEventMapper;
import com.athena.run.mapper.RunMapper;
import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.extension.spring.MybatisSqlSessionFactoryBean;
import java.net.URI;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.data.domain.Range;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceClientConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.connection.stream.MapRecord;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.annotation.AnnotationTransactionAttributeSource;
import org.springframework.transaction.interceptor.TransactionInterceptor;

/** Opt-in verification against isolated PostgreSQL and Redis Streams, including the production Lua scripts. */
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
        keys.add(RunStreamProtocol.epochKey(id));
        keys.add(RunStreamProtocol.metaKey(id));
        keys.add(RunStreamProtocol.streamKey(id));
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
    void takeoverRejectsOldAndFutureEventsAndAppendsIdempotentlyToStream() {
        String id = run(1L);
        assertThat(registry.register(id, "worker-a", 1L)).isTrue();
        assertThat(publisher.publishEphemeral(id, 1L, 1, 1L, "text_delta", "A")).isTrue();
        // Idempotent retry with same deltaSequence=1 succeeds without duplicate XADD
        assertThat(publisher.publishEphemeral(id, 1L, 1, 1L, "text_delta", "A")).isTrue();

        jdbc.update("UPDATE runs SET worker_id = 'worker-b', execution_epoch = 2 WHERE id = ?", id);
        assertThat(registry.register(id, "worker-b", 2L)).isTrue();
        for (int i = 0; i < 100; i++) {
            assertThat(publisher.publishEphemeral(id, 1L, 1, 2L, "text_delta", "old")).isFalse();
        }
        assertThat(publisher.publishEphemeral(id, 3L, 1, 1L, "text_delta", "future")).isFalse();
        assertThat(publisher.publishEphemeral(id, 2L, 1, 1L, "reasoning_delta", "B")).isTrue();

        List<MapRecord<String, Object, Object>> entries =
                redis.opsForStream().range(RunStreamProtocol.streamKey(id), Range.unbounded());
        assertThat(entries).hasSize(4); // epoch_started(1), text_delta(A), epoch_started(2), reasoning_delta(B)
        assertThat(entries.get(1).getValue().get("text")).isEqualTo("A");
        assertThat(entries.get(3).getValue().get("text")).isEqualTo("B");
    }

    @Test
    void reclaimRevokesOnlyTheReclaimedEpochAndKeepsStreamHistory() {
        String id = run(2L);
        assertThat(registry.register(id, "worker-a", 2L)).isTrue();
        assertThat(publisher.publishEphemeral(id, 2L, 1, 1L, "text_delta", "保留")).isTrue();

        publisher.applyTerminalRetention(id, 1L);
        assertThat(redis.getExpire(RunStreamProtocol.streamKey(id), TimeUnit.SECONDS)).isEqualTo(-1L);
        assertThat(publisher.publishEphemeral(id, 2L, 1, 2L, "text_delta", "保留")).isTrue();

        jdbc.update("UPDATE runs SET status = 'failed' WHERE id = ?", id);
        publisher.applyTerminalRetention(id, 2L);

        assertThat(publisher.publishEphemeral(id, 2L, 1, 3L, "text_delta", "过期")).isFalse();
        assertThat(registry.register(id, "worker-a", 2L)).isFalse();
        assertThat(redis.opsForStream().size(RunStreamProtocol.streamKey(id))).isEqualTo(3L);
        assertThat(redis.getExpire(RunStreamProtocol.streamKey(id), TimeUnit.SECONDS)).isPositive();
        assertThat(redis.getExpire(RunStreamProtocol.metaKey(id), TimeUnit.SECONDS)).isPositive();
    }

    @Test
    void missingGateCannotBeCreatedByPublishingOrByAnOldDatabaseOwner() {
        String id = run(1L);
        assertThat(publisher.publishEphemeral(id, 1L, 1, 1L, "text_delta", "missing")).isFalse();
        assertThat(redis.hasKey(RunStreamProtocol.epochKey(id))).isFalse();
        assertThat(registry.register(id, "worker-a", 1L)).isTrue();
        jdbc.update("UPDATE runs SET worker_id = 'worker-b', execution_epoch = 2 WHERE id = ?", id);
        redis.delete(RunStreamProtocol.epochKey(id));
        assertThat(registry.register(id, "worker-a", 1L)).isFalse();
        assertThat(redis.hasKey(RunStreamProtocol.epochKey(id))).isFalse();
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
        assertThat(redis.hasKey(RunStreamProtocol.epochKey(id))).isFalse();
        assertThat(registry.register(id, "worker-b", 2L)).isTrue();
    }

    @Test
    void bigintRegistrationIsMonotonicWithoutLuaFloatingPointRounding() {
        long high = 9_007_199_254_740_993L;
        String id = run(high);
        String key = RunStreamProtocol.epochKey(id);
        assertThat(registry.register(id, "worker-a", high)).isTrue();
        jdbc.update("UPDATE runs SET execution_epoch = ? WHERE id = ?", high - 1, id);
        assertThat(registry.register(id, "worker-a", high - 1)).isFalse();
        assertThat(redis.opsForValue().get(key)).isEqualTo(Long.toString(high));
        assertThat(publisher.publishEphemeral(id, high - 1, 1, 1L, "text_delta", "old")).isFalse();
        assertThat(redis.getExpire(key, TimeUnit.SECONDS)).isPositive();
    }

    @Test
    void capacityLimitMarksStreamIncompleteAndRetentionSetsTtl() {
        String id = run(1L);
        AthenaProperties smallCap = new AthenaProperties();
        smallCap.getRunStream().setMaxPayloadBytesPerRun(1024L);
        RunEventPublisher cappedPublisher =
                new RunEventPublisher(
                        mock(RunMapper.class),
                        mock(RunEventMapper.class),
                        redis,
                        JacksonConfig.sharedJsonMapper(),
                        Clock.systemUTC(),
                        smallCap);
        assertThat(registry.register(id, "worker-a", 1L)).isTrue();
        assertThat(cappedPublisher.publishEphemeral(id, 1L, 1, 1L, "text_delta", "ok")).isTrue();
        assertThat(cappedPublisher.publishEphemeral(id, 1L, 1, 2L, "text_delta", "x".repeat(1024)))
                .isFalse();
        assertThat(redis.opsForHash().get(RunStreamProtocol.metaKey(id), "completeness"))
                .isEqualTo("incomplete");
        assertThat(redis.opsForHash().get(RunStreamProtocol.metaKey(id), "incomplete_reason"))
                .isEqualTo("capacity_exceeded");

        cappedPublisher.applyTerminalRetention(id);
        assertThat(redis.getExpire(RunStreamProtocol.streamKey(id), TimeUnit.SECONDS)).isPositive();
        assertThat(redis.getExpire(RunStreamProtocol.metaKey(id), TimeUnit.SECONDS)).isPositive();
    }

    @Test
    void expiredLeaseAndNonRunningStatusCannotRegister() {
        String id = run(1L);
        jdbc.update("UPDATE runs SET lease_expires_at = CURRENT_TIMESTAMP - INTERVAL '1 second' WHERE id = ?", id);
        assertThat(registry.register(id, "worker-a", 1L)).isFalse();
        jdbc.update("UPDATE runs SET status = 'completed', lease_expires_at = CURRENT_TIMESTAMP + INTERVAL '5 minutes' WHERE id = ?", id);
        assertThat(registry.register(id, "worker-a", 1L)).isFalse();
        assertThat(redis.hasKey(RunStreamProtocol.epochKey(id))).isFalse();
    }
}
