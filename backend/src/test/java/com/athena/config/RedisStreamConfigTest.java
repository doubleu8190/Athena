package com.athena.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

import com.athena.config.RedisStreamConfig.BlockingRedisConnectionProvider;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.autoconfigure.data.redis.RedisAutoConfiguration;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;

class RedisStreamConfigTest {

    private final ApplicationContextRunner contextRunner = new ApplicationContextRunner()
            .withUserConfiguration(RedisStreamConfig.class);

    @Test
    void registersBlockingProviderWithoutConflictingWithPrimaryRedisConnectionFactory() {
        contextRunner
                .withConfiguration(AutoConfigurations.of(RedisAutoConfiguration.class))
                .withPropertyValues(
                        "spring.data.redis.host=127.0.0.1",
                        "spring.data.redis.port=6379")
                .run(context -> {
                    assertThat(context).hasSingleBean(RedisConnectionFactory.class);
                    assertThat(context).hasSingleBean(StringRedisTemplate.class);
                    assertThat(context).hasSingleBean(BlockingRedisConnectionProvider.class);
                    BlockingRedisConnectionProvider provider =
                            context.getBean(BlockingRedisConnectionProvider.class);
                    assertThat(provider.getDelegate().getShareNativeConnection()).isFalse();
                });
    }

    @Test
    void registersBlockingProviderWhenConnectionFactoryBeanPresent() {
        contextRunner
                .withBean(RedisConnectionFactory.class, () -> mock(RedisConnectionFactory.class))
                .run(context -> assertThat(context).hasSingleBean(BlockingRedisConnectionProvider.class));
    }

    @Test
    void skipsBlockingProviderSafelyWhenNoRedisConnectionFactory() {
        contextRunner.run(context ->
                assertThat(context.getBeanProvider(BlockingRedisConnectionProvider.class).getIfAvailable())
                        .isNull());
    }
}
