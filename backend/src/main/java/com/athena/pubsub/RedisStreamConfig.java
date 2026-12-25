package com.athena.pubsub;

import com.athena.access.service.AccessPolicyService;
import com.athena.common.execution.ExecutionStopReason;
import com.athena.graph.scheduler.GraphExecutionControlRegistry;
import com.athena.run.service.RunStreamNotificationHub;
import com.athena.run.service.RunStreamProtocol;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.SmartLifecycle;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.listener.ChannelTopic;
import org.springframework.data.redis.listener.RedisMessageListenerContainer;
import org.springframework.lang.Nullable;

// 通过单个共享 Pub/Sub 监听容器同时承载 Run Stream 唤醒通知与权限快照失效广播，
// 避免每个 SSE 连接或每个频道各自独占物理 Redis 订阅连接与线程。
@Configuration
public class RedisStreamConfig {

    @Bean
    public RedisPubSubRegistrar redisPubSubRegistrar(
            ObjectProvider<RedisConnectionFactory> connectionFactoryProvider,
            ObjectProvider<RunStreamNotificationHub> notificationHubProvider,
            ObjectProvider<AccessPolicyService> accessPolicyServiceProvider,
            ObjectProvider<GraphExecutionControlRegistry> controlRegistryProvider) {
        RedisConnectionFactory connectionFactory = connectionFactoryProvider.getIfAvailable();
        RunStreamNotificationHub notificationHub = notificationHubProvider.getIfAvailable();
        AccessPolicyService accessPolicyService = accessPolicyServiceProvider.getIfAvailable();
        GraphExecutionControlRegistry controlRegistry = controlRegistryProvider.getIfAvailable();
        if (connectionFactory == null
                || (notificationHub == null && accessPolicyService == null && controlRegistry == null)) {
            return null;
        }
        return new RedisPubSubRegistrar(
                connectionFactory, notificationHub, accessPolicyService, controlRegistry);
    }

    public static final class RedisPubSubRegistrar implements SmartLifecycle, DisposableBean {

        private static final Logger log = LoggerFactory.getLogger(RedisPubSubRegistrar.class);

        private final RedisConnectionFactory connectionFactory;
        private final RunStreamNotificationHub notificationHub;
        private final AccessPolicyService accessPolicyService;
        private final GraphExecutionControlRegistry controlRegistry;
        private final AtomicBoolean running = new AtomicBoolean(false);
        private RedisMessageListenerContainer container;
        private ExecutorService subscriptionExecutor;

        public RedisPubSubRegistrar(
                RedisConnectionFactory connectionFactory,
                @Nullable RunStreamNotificationHub notificationHub,
                @Nullable AccessPolicyService accessPolicyService) {
            this(connectionFactory, notificationHub, accessPolicyService, null);
        }

        public RedisPubSubRegistrar(
                RedisConnectionFactory connectionFactory,
                @Nullable RunStreamNotificationHub notificationHub,
                @Nullable AccessPolicyService accessPolicyService,
                @Nullable GraphExecutionControlRegistry controlRegistry) {
            this.connectionFactory = connectionFactory;
            this.notificationHub = notificationHub;
            this.accessPolicyService = accessPolicyService;
            this.controlRegistry = controlRegistry;
        }

        public synchronized int getContainerCount() {
            return container != null ? 1 : 0;
        }

        @Override
        public synchronized void start() {
            if (!running.compareAndSet(false, true)) {
                return;
            }
            try {
                subscriptionExecutor = Executors.newSingleThreadExecutor(r -> {
                    Thread thread = new Thread(r, "athena-redis-pubsub-sub");
                    thread.setDaemon(true);
                    return thread;
                });
                container = new RedisMessageListenerContainer();
                container.setConnectionFactory(connectionFactory);
                // listener 仅做解码与内存通知，直接同步派发避免高频创建线程
                container.setTaskExecutor(Runnable::run);
                container.setSubscriptionExecutor(subscriptionExecutor);
                container.setErrorHandler(err -> log.warn(
                        "redis_pubsub_error err={}",
                        err != null ? err.getMessage() : "unknown"));
                if (notificationHub != null || controlRegistry != null) {
                    container.addMessageListener(
                            (message, pattern) -> handleRunNotify(message.getBody()),
                            ChannelTopic.of(RunStreamProtocol.NOTIFY_CHANNEL));
                }
                if (accessPolicyService != null) {
                    container.addMessageListener(
                            (message, pattern) -> handleAccessEvict(message.getBody()),
                            ChannelTopic.of(AccessPolicyService.SNAPSHOT_EVICT_CHANNEL));
                }
                container.afterPropertiesSet();
                container.start();
            } catch (RuntimeException e) {
                log.warn("redis_pubsub_start_failed err={}", e.getMessage());
                stop();
                throw e;
            }
        }

        @Override
        public synchronized void stop() {
            if (!running.compareAndSet(true, false)
                    && container == null
                    && subscriptionExecutor == null) {
                return;
            }
            if (container != null) {
                try {
                    container.stop();
                } catch (Exception e) {
                    log.debug("redis_pubsub_stop_failed err={}", e.getMessage());
                }
                try {
                    container.destroy();
                } catch (Exception e) {
                    log.debug("redis_pubsub_destroy_failed err={}", e.getMessage());
                }
                container = null;
            }
            if (subscriptionExecutor != null) {
                subscriptionExecutor.shutdownNow();
                subscriptionExecutor = null;
            }
        }

        @Override
        public boolean isRunning() {
            return running.get();
        }

        public void handleRunNotify(byte[] body) {
            if (body == null || body.length == 0) {
                return;
            }
            String payload = new String(body, StandardCharsets.UTF_8);
            if (payload.startsWith(RunStreamProtocol.CANCEL_NOTIFY_PREFIX)) {
                if (controlRegistry != null) {
                    String runId = payload.substring(RunStreamProtocol.CANCEL_NOTIFY_PREFIX.length());
                    controlRegistry.signalCancel(runId, ExecutionStopReason.USER_CANCELLED);
                }
                return;
            }
            if (notificationHub == null) {
                return;
            }
            if (payload.startsWith(RunStreamProtocol.EVENT_NOTIFY_PREFIX)) {
                notificationHub.notifyRunEvent(
                        payload.substring(RunStreamProtocol.EVENT_NOTIFY_PREFIX.length()));
            } else {
                notificationHub.notifyRun(payload);
            }
        }

        public void handleAccessEvict(byte[] body) {
            if (accessPolicyService == null || body == null || body.length == 0) {
                return;
            }
            String payload = new String(body, StandardCharsets.UTF_8);
            if (AccessPolicyService.EVICT_ALL_TOKEN.equals(payload)) {
                accessPolicyService.evictLocalAllUserSnapshots();
            } else {
                accessPolicyService.evictLocalUserSnapshot(payload);
            }
        }

        @Override
        public void destroy() {
            stop();
        }
    }
}
