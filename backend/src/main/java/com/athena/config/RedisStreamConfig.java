package com.athena.config;

import com.athena.config.properties.RunStreamProperties;
import java.net.URI;
import java.time.Duration;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.beans.factory.InitializingBean;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.data.redis.RedisProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.connection.RedisConnection;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.connection.RedisPassword;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceClientConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;

// 使用独立包装类型（不实现 RedisConnectionFactory），避免与全局 RedisConnectionFactory / StringRedisTemplate Bean 冲突；
// 每个 SSE 连接借用独立非共享物理连接执行 XREAD BLOCK。
@Configuration
public class RedisStreamConfig {

    @Bean
    public BlockingRedisConnectionProvider runStreamBlockingConnectionProvider(
            ObjectProvider<RedisConnectionFactory> primaryConnectionFactoryProvider,
            ObjectProvider<RedisProperties> springRedisPropertiesProvider,
            ObjectProvider<RunStreamProperties> runStreamPropertiesProvider,
            ObjectProvider<com.athena.config.properties.RedisProperties> athenaRedisPropertiesProvider) {
        if (primaryConnectionFactoryProvider.getIfAvailable() == null) {
            return null;
        }
        RunStreamProperties runStreamProps = runStreamPropertiesProvider.getIfAvailable();
        com.athena.config.properties.RedisProperties athenaRedisProps =
                athenaRedisPropertiesProvider.getIfAvailable();
        RedisProperties springProps = springRedisPropertiesProvider.getIfAvailable();
        Duration commandTimeout = resolveCommandTimeout(runStreamProps);
        String configuredUrl = resolveConfiguredUrl(springProps, athenaRedisProps);

        RedisStandaloneConfiguration standalone = new RedisStandaloneConfiguration();
        boolean useSsl =
                configuredUrl != null
                        ? applyUrlConfiguration(standalone, configuredUrl)
                        : applySpringProperties(standalone, springProps);

        LettuceClientConfiguration.LettuceClientConfigurationBuilder clientBuilder =
                LettuceClientConfiguration.builder().commandTimeout(commandTimeout);
        if (useSsl) {
            clientBuilder.useSsl();
        }
        LettuceConnectionFactory factory =
                new LettuceConnectionFactory(standalone, clientBuilder.build());
        factory.setShareNativeConnection(false);
        return new BlockingRedisConnectionProvider(factory);
    }

    private static Duration resolveCommandTimeout(RunStreamProperties runStreamProps) {
        long readBlockMs =
                runStreamProps != null ? Math.max(100L, runStreamProps.getReadBlockMs()) : 1_000L;
        return Duration.ofMillis(Math.max(5_000L, readBlockMs + 4_000L));
    }

    private static String resolveConfiguredUrl(
            RedisProperties springProps,
            com.athena.config.properties.RedisProperties athenaRedisProps) {
        if (springProps != null && hasText(springProps.getUrl())) {
            return springProps.getUrl();
        }
        if (athenaRedisProps != null && hasText(athenaRedisProps.getUrl())) {
            return athenaRedisProps.getUrl();
        }
        return null;
    }

    private static boolean applyUrlConfiguration(
            RedisStandaloneConfiguration standalone, String configuredUrl) {
        URI uri = URI.create(configuredUrl.trim());
        if (hasText(uri.getHost())) {
            standalone.setHostName(uri.getHost());
        }
        if (uri.getPort() > 0) {
            standalone.setPort(uri.getPort());
        }
        applyUserInfo(standalone, uri.getUserInfo());
        applyDatabasePath(standalone, uri.getPath());
        return "rediss".equalsIgnoreCase(uri.getScheme());
    }

    private static void applyUserInfo(RedisStandaloneConfiguration standalone, String userInfo) {
        if (!hasText(userInfo)) {
            return;
        }
        int colonIdx = userInfo.indexOf(':');
        if (colonIdx < 0) {
            standalone.setPassword(RedisPassword.of(userInfo));
            return;
        }
        String user = userInfo.substring(0, colonIdx);
        String pass = userInfo.substring(colonIdx + 1);
        if (!user.isEmpty()) {
            standalone.setUsername(user);
        }
        if (!pass.isEmpty()) {
            standalone.setPassword(RedisPassword.of(pass));
        }
    }

    private static void applyDatabasePath(RedisStandaloneConfiguration standalone, String path) {
        if (path == null || path.length() <= 1) {
            return;
        }
        try {
            standalone.setDatabase(Integer.parseInt(path.substring(1)));
        } catch (NumberFormatException ignored) {
            // 非数字库索引保持默认 0 号库
        }
    }

    private static boolean applySpringProperties(
            RedisStandaloneConfiguration standalone, RedisProperties springProps) {
        if (springProps == null) {
            return false;
        }
        standalone.setHostName(springProps.getHost());
        standalone.setPort(springProps.getPort());
        standalone.setDatabase(springProps.getDatabase());
        if (hasText(springProps.getUsername())) {
            standalone.setUsername(springProps.getUsername());
        }
        if (springProps.getPassword() != null && !springProps.getPassword().isEmpty()) {
            standalone.setPassword(RedisPassword.of(springProps.getPassword()));
        }
        return springProps.getSsl() != null && springProps.getSsl().isEnabled();
    }

    private static boolean hasText(String value) {
        return value != null && !value.isBlank();
    }

    public static final class BlockingRedisConnectionProvider
            implements InitializingBean, DisposableBean {

        private final LettuceConnectionFactory delegate;

        public BlockingRedisConnectionProvider(LettuceConnectionFactory delegate) {
            this.delegate = delegate;
        }

        public RedisConnection getConnection() {
            return delegate.getConnection();
        }

        public LettuceConnectionFactory getDelegate() {
            return delegate;
        }

        @Override
        public void afterPropertiesSet() {
            delegate.afterPropertiesSet();
            delegate.start();
        }

        @Override
        public void destroy() {
            delegate.destroy();
        }
    }
}
