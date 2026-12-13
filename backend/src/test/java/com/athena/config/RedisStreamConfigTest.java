package com.athena.config;

import static org.assertj.core.api.Assertions.assertThat;

import com.athena.config.RedisStreamConfig.BlockingRedisConnectionProvider;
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
                .withBean(
                        RedisConnectionFactory.class,
                        () -> new LettuceConnectionFactory(new RedisStandaloneConfiguration("127.0.0.1", 6379)))
                .run(context -> {
                    assertThat(context).hasSingleBean(BlockingRedisConnectionProvider.class);
                    BlockingRedisConnectionProvider provider =
                            context.getBean(BlockingRedisConnectionProvider.class);
                    assertThat(provider.getDelegate().getShareNativeConnection()).isFalse();
                });
    }

    @Test
    void configuresBlockingProviderFromRedisUrlAndAthenaFallback() {
        com.athena.config.properties.RedisProperties redisProps =
                new com.athena.config.properties.RedisProperties();
        redisProps.setUrl("rediss://user:secret@127.0.0.1:6380/2");
        com.athena.config.properties.RunStreamProperties runStreamProps =
                new com.athena.config.properties.RunStreamProperties();
        runStreamProps.setReadBlockMs(2_000L);

        contextRunner
                .withBean(
                        RedisConnectionFactory.class,
                        () -> new LettuceConnectionFactory(new RedisStandaloneConfiguration("127.0.0.1", 6379)))
                .withBean(com.athena.config.properties.RedisProperties.class, () -> redisProps)
                .withBean(com.athena.config.properties.RunStreamProperties.class, () -> runStreamProps)
                .run(context -> {
                    BlockingRedisConnectionProvider provider =
                            context.getBean(BlockingRedisConnectionProvider.class);
                    LettuceConnectionFactory delegate = provider.getDelegate();
                    assertThat(delegate.getHostName()).isEqualTo("127.0.0.1");
                    assertThat(delegate.getPort()).isEqualTo(6380);
                    assertThat(delegate.getDatabase()).isEqualTo(2);
                    assertThat(delegate.isUseSsl()).isTrue();
                    assertThat(delegate.getShareNativeConnection()).isFalse();
                });
    }

    @Test
    void skipsBlockingProviderSafelyWhenNoRedisConnectionFactory() {
        contextRunner.run(context ->
                assertThat(context.getBeanProvider(BlockingRedisConnectionProvider.class).getIfAvailable())
                        .isNull());
    }
}
