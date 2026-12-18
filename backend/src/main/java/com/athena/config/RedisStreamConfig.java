package com.athena.config;

import com.athena.access.service.AccessPolicyService;
import com.athena.config.properties.RunStreamProperties;
import com.athena.run.service.RunStreamNotificationHub;
import com.athena.run.service.RunStreamProtocol;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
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
import org.springframework.data.redis.connection.MessageListener;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.listener.ChannelTopic;
import org.springframework.data.redis.listener.RedisMessageListenerContainer;

// 通过固定数量的分片 Pub/Sub 监听容器接收 Run Stream 写入通知并唤醒本地 SSE 虚拟线程，
// 避免每个 SSE 连接独占物理 Redis 阻塞连接。
@Configuration
public class RedisStreamConfig {

    @Bean
    public RunStreamPubSubRegistrar runStreamPubSubRegistrar(
            ObjectProvider<RedisConnectionFactory> connectionFactoryProvider,
            ObjectProvider<RunStreamNotificationHub> notificationHubProvider,
            ObjectProvider<RunStreamProperties> runStreamPropertiesProvider) {
        RedisConnectionFactory connectionFactory = connectionFactoryProvider.getIfAvailable();
        RunStreamNotificationHub notificationHub = notificationHubProvider.getIfAvailable();
        if (connectionFactory == null || notificationHub == null) {
            return null;
        }
        RunStreamProperties runStreamProps = runStreamPropertiesProvider.getIfAvailable();
        int notifyPubSubConnections = runStreamProps != null
                ? Math.max(1, runStreamProps.notifyPubSubConnections())
                : RunStreamProperties.defaults().notifyPubSubConnections();
        return new RunStreamPubSubRegistrar(
                connectionFactory, notificationHub, notifyPubSubConnections);
    }

    public static final class RunStreamPubSubRegistrar implements SmartLifecycle, DisposableBean {

        private static final Logger log = LoggerFactory.getLogger(RunStreamPubSubRegistrar.class);

        private final RedisConnectionFactory connectionFactory;
        private final RunStreamNotificationHub notificationHub;
        private final int notifyPubSubConnections;
        private final List<RedisMessageListenerContainer> containers = new ArrayList<>();
        private final List<ExecutorService> subscriptionExecutors = new ArrayList<>();
        private final AtomicBoolean running = new AtomicBoolean(false);

        public RunStreamPubSubRegistrar(
                RedisConnectionFactory connectionFactory,
                RunStreamNotificationHub notificationHub,
                int notifyPubSubConnections) {
            this.connectionFactory = connectionFactory;
            this.notificationHub = notificationHub;
            this.notifyPubSubConnections = Math.max(1, notifyPubSubConnections);
        }

        public synchronized int getContainerCount() {
            return containers.size();
        }

        @Override
        public synchronized void start() {
            if (!running.compareAndSet(false, true)) {
                return;
            }
            MessageListener listener = (message, pattern) -> {
                byte[] body = message.getBody();
                if (body == null || body.length == 0) {
                    return;
                }
                String runId = new String(body, StandardCharsets.UTF_8);
                notificationHub.notifyRun(runId);
            };
            try {
                for (int i = 0; i < notifyPubSubConnections; i++) {
                    int shardIndex = i;
                    ExecutorService subscriptionExecutor = Executors.newSingleThreadExecutor(r -> {
                        Thread thread = new Thread(r, "athena-redis-pubsub-sub-" + shardIndex);
                        thread.setDaemon(true);
                        return thread;
                    });
                    subscriptionExecutors.add(subscriptionExecutor);

                    RedisMessageListenerContainer container = new RedisMessageListenerContainer();
                    container.setConnectionFactory(connectionFactory);
                    // listener 仅做解码与内存唤醒，直接同步派发避免 SimpleAsyncTaskExecutor 高频创建线程
                    container.setTaskExecutor(Runnable::run);
                    container.setSubscriptionExecutor(subscriptionExecutor);
                    container.setErrorHandler(err -> log.warn(
                            "run_stream_pubsub_error shard={} err={}",
                            shardIndex,
                            err != null ? err.getMessage() : "unknown"));
                    container.addMessageListener(
                            listener,
                            ChannelTopic.of(RunStreamProtocol.notifyChannelForShard(i)));
                    containers.add(container);
                    container.afterPropertiesSet();
                    container.start();
                }
            } catch (RuntimeException e) {
                log.warn("run_stream_pubsub_start_failed err={}", e.getMessage());
                stop();
                throw e;
            }
        }

        @Override
        public synchronized void stop() {
            if (!running.compareAndSet(true, false)
                    && containers.isEmpty()
                    && subscriptionExecutors.isEmpty()) {
                return;
            }
            for (RedisMessageListenerContainer container : containers) {
                try {
                    container.stop();
                } catch (Exception e) {
                    log.debug("run_stream_pubsub_stop_failed err={}", e.getMessage());
                }
                try {
                    container.destroy();
                } catch (Exception e) {
                    log.debug("run_stream_pubsub_destroy_failed err={}", e.getMessage());
                }
            }
            containers.clear();
            for (ExecutorService executor : subscriptionExecutors) {
                executor.shutdownNow();
            }
            subscriptionExecutors.clear();
        }

        @Override
        public boolean isRunning() {
            return running.get();
        }

        @Override
        public void destroy() {
            stop();
        }
    }

    @Bean
    public AccessSnapshotPubSubRegistrar accessSnapshotPubSubRegistrar(
            ObjectProvider<RedisConnectionFactory> connectionFactoryProvider,
            ObjectProvider<AccessPolicyService> accessPolicyServiceProvider) {
        RedisConnectionFactory connectionFactory = connectionFactoryProvider.getIfAvailable();
        AccessPolicyService accessPolicyService = accessPolicyServiceProvider.getIfAvailable();
        if (connectionFactory == null || accessPolicyService == null) {
            return null;
        }
        return new AccessSnapshotPubSubRegistrar(connectionFactory, accessPolicyService);
    }

    public static final class AccessSnapshotPubSubRegistrar implements SmartLifecycle, DisposableBean {

        private static final Logger log = LoggerFactory.getLogger(AccessSnapshotPubSubRegistrar.class);

        private final RedisConnectionFactory connectionFactory;
        private final AccessPolicyService accessPolicyService;
        private final AtomicBoolean running = new AtomicBoolean(false);
        private RedisMessageListenerContainer container;
        private ExecutorService subscriptionExecutor;

        public AccessSnapshotPubSubRegistrar(
                RedisConnectionFactory connectionFactory,
                AccessPolicyService accessPolicyService) {
            this.connectionFactory = connectionFactory;
            this.accessPolicyService = accessPolicyService;
        }

        @Override
        public synchronized void start() {
            if (!running.compareAndSet(false, true)) {
                return;
            }
            MessageListener listener = (message, pattern) -> handleMessage(message.getBody());
            try {
                subscriptionExecutor = Executors.newSingleThreadExecutor(r -> {
                    Thread thread = new Thread(r, "athena-access-evict-sub");
                    thread.setDaemon(true);
                    return thread;
                });
                container = new RedisMessageListenerContainer();
                container.setConnectionFactory(connectionFactory);
                container.setTaskExecutor(Runnable::run);
                container.setSubscriptionExecutor(subscriptionExecutor);
                container.setErrorHandler(err -> log.warn(
                        "access_snapshot_pubsub_error err={}",
                        err != null ? err.getMessage() : "unknown"));
                container.addMessageListener(
                        listener,
                        ChannelTopic.of(AccessPolicyService.SNAPSHOT_EVICT_CHANNEL));
                container.afterPropertiesSet();
                container.start();
            } catch (RuntimeException e) {
                log.warn("access_snapshot_pubsub_start_failed err={}", e.getMessage());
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
                    log.debug("access_snapshot_pubsub_stop_failed err={}", e.getMessage());
                }
                try {
                    container.destroy();
                } catch (Exception e) {
                    log.debug("access_snapshot_pubsub_destroy_failed err={}", e.getMessage());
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

        public void handleMessage(byte[] body) {
            if (body == null || body.length == 0) {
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
