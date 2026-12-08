package com.athena.config;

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

/**
 * Redis Streams 阻塞读取专用连接配置。
 * 使用独立包装类型（不实现 RedisConnectionFactory），避免与 Spring Boot 自动配置的全局
 * RedisConnectionFactory / StringRedisTemplate 发生 Bean 冲突；每个 SSE 连接借用独立非共享物理连接执行 XREAD BLOCK。
 */
@Configuration
public class RedisStreamConfig {

    @Bean
    public BlockingRedisConnectionProvider runStreamBlockingConnectionProvider(
            ObjectProvider<RedisConnectionFactory> primaryConnectionFactoryProvider,
            ObjectProvider<RedisProperties> springRedisPropertiesProvider,
            ObjectProvider<AthenaProperties> athenaPropertiesProvider) {
        if (primaryConnectionFactoryProvider.getIfAvailable() == null) {
            return null;
        }
        AthenaProperties athenaProps = athenaPropertiesProvider.getIfAvailable();
        RedisProperties springProps = springRedisPropertiesProvider.getIfAvailable();
        long readBlockMs =
                athenaProps != null && athenaProps.getRunStream() != null
                        ? Math.max(100L, athenaProps.getRunStream().getReadBlockMs())
                        : 1_000L;
        Duration commandTimeout = Duration.ofMillis(Math.max(5_000L, readBlockMs + 4_000L));

        String configuredUrl =
                springProps != null && springProps.getUrl() != null && !springProps.getUrl().isBlank()
                        ? springProps.getUrl()
                        : (athenaProps != null
                                        && athenaProps.getRedis() != null
                                        && athenaProps.getRedis().getUrl() != null
                                        && !athenaProps.getRedis().getUrl().isBlank()
                                ? athenaProps.getRedis().getUrl()
                                : null);

        RedisStandaloneConfiguration standalone = new RedisStandaloneConfiguration();
        boolean useSsl = false;
        if (configuredUrl != null) {
            URI uri = URI.create(configuredUrl.trim());
            useSsl = "rediss".equalsIgnoreCase(uri.getScheme());
            if (uri.getHost() != null && !uri.getHost().isBlank()) {
                standalone.setHostName(uri.getHost());
            }
            if (uri.getPort() > 0) {
                standalone.setPort(uri.getPort());
            }
            if (uri.getUserInfo() != null && !uri.getUserInfo().isBlank()) {
                String userInfo = uri.getUserInfo();
                int colonIdx = userInfo.indexOf(':');
                if (colonIdx >= 0) {
                    String user = userInfo.substring(0, colonIdx);
                    String pass = userInfo.substring(colonIdx + 1);
                    if (!user.isEmpty()) {
                        standalone.setUsername(user);
                    }
                    if (!pass.isEmpty()) {
                        standalone.setPassword(RedisPassword.of(pass));
                    }
                } else {
                    standalone.setPassword(RedisPassword.of(userInfo));
                }
            }
            if (uri.getPath() != null && uri.getPath().length() > 1) {
                try {
                    standalone.setDatabase(Integer.parseInt(uri.getPath().substring(1)));
                } catch (NumberFormatException ignored) {
                    // 忽略非数字库索引
                }
            }
        } else if (springProps != null) {
            standalone.setHostName(springProps.getHost());
            standalone.setPort(springProps.getPort());
            standalone.setDatabase(springProps.getDatabase());
            if (springProps.getUsername() != null && !springProps.getUsername().isBlank()) {
                standalone.setUsername(springProps.getUsername());
            }
            if (springProps.getPassword() != null && !springProps.getPassword().isEmpty()) {
                standalone.setPassword(RedisPassword.of(springProps.getPassword()));
            }
            useSsl = springProps.getSsl() != null && springProps.getSsl().isEnabled();
        }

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

    /** 独立阻塞 Redis 连接提供器，避免多 RedisConnectionFactory Bean 歧义并管理底层 Lettuce 生命周期。 */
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
