package com.athena.config;

import static org.assertj.core.api.Assertions.assertThat;

import com.athena.pubsub.RedisStreamConfig;
import com.athena.pubsub.RedisStreamConfig.RedisPubSubRegistrar;
import com.athena.run.service.RunStreamNotificationHub;
import com.athena.run.service.RunStreamProtocol;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.autoconfigure.data.redis.RedisAutoConfiguration;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;

class RedisStreamConfigTest {

    private final ApplicationContextRunner contextRunner = new ApplicationContextRunner()
            .withUserConfiguration(RedisStreamConfig.class);

    @Test
    void registersSingleSharedPubSubContainerWithoutConflictingWithPrimaryRedis() {
        contextRunner
                .withConfiguration(AutoConfigurations.of(RedisAutoConfiguration.class))
                .withBean(RunStreamNotificationHub.class, RunStreamNotificationHub::new)
                .withPropertyValues(
                        "spring.data.redis.host=127.0.0.1",
                        "spring.data.redis.port=6379")
                .run(context -> {
                    assertThat(context).hasSingleBean(RedisConnectionFactory.class);
                    assertThat(context).hasSingleBean(StringRedisTemplate.class);
                    assertThat(context).hasSingleBean(RedisPubSubRegistrar.class);
                    RedisPubSubRegistrar registrar =
                            context.getBean(RedisPubSubRegistrar.class);
                    assertThat(registrar.getContainerCount()).isEqualTo(1);
                });
    }

    @Test
    void skipsPubSubRegistrarSafelyWhenNoRedisConnectionFactory() {
        contextRunner
                .withBean(RunStreamNotificationHub.class, RunStreamNotificationHub::new)
                .run(context ->
                        assertThat(context.getBeanProvider(RedisPubSubRegistrar.class).getIfAvailable())
                                .isNull());
    }

    @Test
    void skipsPubSubRegistrarSafelyWhenNoSubscribersAvailable() {
        contextRunner
                .withBean(
                        RedisConnectionFactory.class,
                        () -> new LettuceConnectionFactory(new RedisStandaloneConfiguration("127.0.0.1", 6379)))
                .run(context ->
                        assertThat(context.getBeanProvider(RedisPubSubRegistrar.class).getIfAvailable())
                                .isNull());
    }

    @Test
    void handleRunNotifyDistinguishesTokenWakeupFromEventWakeupAndIgnoresEmptyPayloads()
            throws Exception {
        RunStreamNotificationHub hub = new RunStreamNotificationHub();
        RedisPubSubRegistrar registrar = new RedisPubSubRegistrar(null, hub, null);

        try (RunStreamNotificationHub.Subscription sub = hub.register("run_1")) {
            // 空或无效载荷不应触发唤醒
            registrar.handleRunNotify(null);
            registrar.handleRunNotify(new byte[0]);
            registrar.handleRunNotify(RunStreamProtocol.EVENT_NOTIFY_PREFIX.getBytes(StandardCharsets.UTF_8));
            assertThat(sub.await(50L)).isFalse();
            assertThat(sub.consumeEventPending()).isFalse();

            // 普通 token 唤醒不置位 eventPending
            registrar.handleRunNotify("run_1".getBytes(StandardCharsets.UTF_8));
            assertThat(sub.await(100L)).isTrue();
            assertThat(sub.consumeEventPending()).isFalse();

            // 事件唤醒置位 eventPending，且后续普通唤醒不会覆盖它，消费后幂等复位
            registrar.handleRunNotify(
                    RunStreamProtocol.formatEventNotifyPayload("run_1").getBytes(StandardCharsets.UTF_8));
            registrar.handleRunNotify("run_1".getBytes(StandardCharsets.UTF_8));
            assertThat(sub.await(100L)).isTrue();
            assertThat(sub.consumeEventPending()).isTrue();
            assertThat(sub.consumeEventPending()).isFalse();
        }
    }
}
