package com.athena.config;

import static org.assertj.core.api.Assertions.assertThat;

import com.athena.config.RedisStreamConfig.RunStreamPubSubRegistrar;
import com.athena.config.properties.RunStreamProperties;
import com.athena.run.service.RunStreamNotificationHub;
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
    void registersSinglePubSubContainerByDefaultWithoutConflictingWithPrimaryRedis() {
        contextRunner
                .withConfiguration(AutoConfigurations.of(RedisAutoConfiguration.class))
                .withBean(RunStreamNotificationHub.class, RunStreamNotificationHub::new)
                .withPropertyValues(
                        "spring.data.redis.host=127.0.0.1",
                        "spring.data.redis.port=6379")
                .run(context -> {
                    assertThat(context).hasSingleBean(RedisConnectionFactory.class);
                    assertThat(context).hasSingleBean(StringRedisTemplate.class);
                    assertThat(context).hasSingleBean(RunStreamPubSubRegistrar.class);
                    RunStreamPubSubRegistrar registrar =
                            context.getBean(RunStreamPubSubRegistrar.class);
                    assertThat(registrar.getContainerCount()).isEqualTo(1);
                });
    }

    @Test
    void registersConfiguredNumberOfPubSubContainers() {
        RunStreamProperties runStreamProps =
                TestProperties.runStream().notifyPubSubConnections(3).build();

        contextRunner
                .withBean(
                        RedisConnectionFactory.class,
                        () -> new LettuceConnectionFactory(new RedisStandaloneConfiguration("127.0.0.1", 6379)))
                .withBean(RunStreamNotificationHub.class, RunStreamNotificationHub::new)
                .withBean(RunStreamProperties.class, () -> runStreamProps)
                .run(context -> {
                    assertThat(context).hasSingleBean(RunStreamPubSubRegistrar.class);
                    RunStreamPubSubRegistrar registrar =
                            context.getBean(RunStreamPubSubRegistrar.class);
                    assertThat(registrar.getContainerCount()).isEqualTo(3);
                });
    }

    @Test
    void skipsPubSubRegistrarSafelyWhenNoRedisConnectionFactory() {
        contextRunner
                .withBean(RunStreamNotificationHub.class, RunStreamNotificationHub::new)
                .run(context ->
                        assertThat(context.getBeanProvider(RunStreamPubSubRegistrar.class).getIfAvailable())
                                .isNull());
    }

    @Test
    void skipsPubSubRegistrarSafelyWhenNoNotificationHub() {
        contextRunner
                .withBean(
                        RedisConnectionFactory.class,
                        () -> new LettuceConnectionFactory(new RedisStandaloneConfiguration("127.0.0.1", 6379)))
                .run(context ->
                        assertThat(context.getBeanProvider(RunStreamPubSubRegistrar.class).getIfAvailable())
                                .isNull());
    }
}
