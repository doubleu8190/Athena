package com.athena.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.autoconfigure.data.redis.RedisAutoConfiguration;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.listener.RedisMessageListenerContainer;

class RedisPubSubConfigTest {

    private final ApplicationContextRunner contextRunner = new ApplicationContextRunner()
            .withUserConfiguration(RedisPubSubConfig.class);

    @Test
    void registersContainerWhenConnectionFactoryProvidedByAutoConfiguration() {
        contextRunner
                .withConfiguration(AutoConfigurations.of(RedisAutoConfiguration.class))
                .withPropertyValues(
                        "spring.data.redis.host=127.0.0.1",
                        "spring.data.redis.port=6379")
                .run(context -> {
                    assertThat(context).hasSingleBean(RedisConnectionFactory.class);
                    assertThat(context).hasSingleBean(RedisMessageListenerContainer.class);
                });
    }

    @Test
    void registersContainerWhenConnectionFactoryBeanPresent() {
        contextRunner
                .withBean(RedisConnectionFactory.class, () -> mock(RedisConnectionFactory.class))
                .run(context -> assertThat(context).hasSingleBean(RedisMessageListenerContainer.class));
    }

    @Test
    void skipsContainerSafelyWhenNoRedisConnectionFactory() {
        contextRunner.run(context ->
                assertThat(context.getBeanProvider(RedisMessageListenerContainer.class).getIfAvailable())
                        .isNull());
    }
}
