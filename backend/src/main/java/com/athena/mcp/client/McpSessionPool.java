package com.athena.mcp.client;

import com.athena.mcp.model.McpModels.McpServerConfig;
import com.athena.web.DomainException;
import io.modelcontextprotocol.modern.McpException;
import io.modelcontextprotocol.spec.McpError;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.LongSupplier;
import org.springframework.http.HttpStatus;

final class McpSessionPool {

    private static final Duration POOL_REQUEST_TIMEOUT = Duration.ofHours(24);
    private static final Duration HEALTH_CHECK_TIMEOUT = Duration.ofSeconds(2);

    private final McpClientConnector connector;
    private final McpSessionPoolProperties poolProperties;
    private final LongSupplier ticker;
    private final long idleTimeoutNanos;
    private final long ttlNanos;
    private final long healthCheckIntervalNanos;
    private final ConcurrentHashMap<SessionKey, SessionHandle> sessions = new ConcurrentHashMap<>();
    private final AtomicLong closedSessionCounter = new AtomicLong();
    private final ScheduledExecutorService evictionExecutor;
    private volatile boolean closed;

    @FunctionalInterface
    interface ClientOperation<T> {
        T execute(McpClientAdapter client, long deadlineNanos);
    }

    McpSessionPool(
            McpClientConnector connector,
            McpSessionPoolProperties poolProperties,
            LongSupplier ticker) {
        this.connector = Objects.requireNonNull(connector, "connector must not be null");
        this.poolProperties = Objects.requireNonNull(poolProperties, "poolProperties must not be null");
        this.ticker = Objects.requireNonNull(ticker, "ticker must not be null");
        this.idleTimeoutNanos = Duration.ofSeconds(poolProperties.idleTimeoutSeconds()).toNanos();
        this.ttlNanos = Duration.ofSeconds(poolProperties.ttlSeconds()).toNanos();
        this.healthCheckIntervalNanos =
                Duration.ofSeconds(poolProperties.healthCheckIntervalSeconds()).toNanos();
        if (poolProperties.enabled()
                && (poolProperties.idleTimeoutSeconds() > 0 || poolProperties.ttlSeconds() > 0)) {
            long evictionIntervalSeconds = resolveEvictionIntervalSeconds(poolProperties);
            this.evictionExecutor = Executors.newSingleThreadScheduledExecutor(
                    runnable -> {
                        Thread thread = new Thread(runnable, "mcp-session-pool-evictor");
                        thread.setDaemon(true);
                        return thread;
                    });
            this.evictionExecutor.scheduleAtFixedRate(
                    () -> {
                        try {
                            evictExpiredSessions();
                        } catch (Exception ignored) {
                            // 后台驱逐异常不影响定时任务继续运行
                        }
                    },
                    evictionIntervalSeconds,
                    evictionIntervalSeconds,
                    TimeUnit.SECONDS);
        } else {
            this.evictionExecutor = null;
        }
    }

    private static long resolveEvictionIntervalSeconds(McpSessionPoolProperties props) {
        long candidate = Long.MAX_VALUE;
        if (props.idleTimeoutSeconds() > 0) {
            candidate = Math.min(candidate, props.idleTimeoutSeconds());
        }
        if (props.healthCheckIntervalSeconds() > 0) {
            candidate = Math.min(candidate, props.healthCheckIntervalSeconds());
        }
        if (candidate == Long.MAX_VALUE) {
            candidate = 30L;
        }
        return Math.max(30L, candidate);
    }

    <T> T execute(
            String serverId,
            McpServerConfig config,
            Map<String, String> secrets,
            Duration timeout,
            boolean discovery,
            boolean allowOperationRetry,
            ClientOperation<T> operation) {
        if (closed) {
            throw new DomainException(HttpStatus.SERVICE_UNAVAILABLE, "mcp_client_closed");
        }
        if (!poolProperties.enabled()) {
            return withEphemeralClient(config, secrets, timeout, discovery, operation);
        }
        Map<String, String> safeSecrets = secrets != null ? secrets : Map.of();
        long deadlineNanos = System.nanoTime() + timeout.toNanos();
        SessionKey key = new SessionKey(serverId, connector.configFingerprint(config, safeSecrets));
        PooledAttempt<T> first = attemptPooledCall(
                key,
                config,
                safeSecrets,
                deadlineNanos,
                discovery,
                allowOperationRetry,
                operation);
        if (first.failure() == null) {
            return first.result();
        }
        if (!first.retryable() || closed) {
            throw McpTransportExceptionMapper.mapAttemptFailure(first.failure(), discovery);
        }
        PooledAttempt<T> second = attemptPooledCall(
                key,
                config,
                safeSecrets,
                deadlineNanos,
                discovery,
                allowOperationRetry,
                operation);
        if (second.failure() == null) {
            return second.result();
        }
        throw McpTransportExceptionMapper.mapAttemptFailure(second.failure(), discovery);
    }

    private <T> T withEphemeralClient(
            McpServerConfig config,
            Map<String, String> secrets,
            Duration timeout,
            boolean discovery,
            ClientOperation<T> operation) {
        Map<String, String> safeSecrets = secrets != null ? secrets : Map.of();
        long deadlineNanos = System.nanoTime() + timeout.toNanos();
        McpClientAdapter adapter = null;
        try {
            adapter = connector.openClientWithProbe(config, safeSecrets, timeout, deadlineNanos, discovery);
            return operation.execute(adapter, deadlineNanos);
        } catch (DomainException e) {
            throw e;
        } catch (Exception e) {
            throw McpTransportExceptionMapper.mapTransportException(e, discovery);
        } finally {
            if (adapter != null) {
                adapter.close(true);
            }
        }
    }

    private <T> PooledAttempt<T> attemptPooledCall(
            SessionKey key,
            McpServerConfig config,
            Map<String, String> safeSecrets,
            long deadlineNanos,
            boolean discovery,
            boolean allowOperationRetry,
            ClientOperation<T> operation) {
        AcquiredSession acquired = null;
        SessionHandle handle = null;
        boolean initialized = false;
        try {
            acquired = acquireSession(key, ticker.getAsLong());
            handle = acquired.handle();
            initializeSession(handle, config, safeSecrets, deadlineNanos, discovery);
            initialized = true;
            healthCheck(acquired, deadlineNanos, discovery);
            T result = operation.execute(handle.adapter(), deadlineNanos);
            return new PooledAttempt<>(result, null, false);
        } catch (Error error) {
            throw error;
        } catch (Throwable raw) {
            boolean retryable = handle != null
                    && handleAttemptFailure(
                            key,
                            handle,
                            initialized,
                            raw,
                            deadlineNanos,
                            allowOperationRetry);
            return new PooledAttempt<>(null, raw, retryable);
        } finally {
            if (acquired != null) {
                completePendingHealthCheckIfAborted(acquired);
                releaseSession(acquired.handle());
            }
        }
    }

    private boolean handleAttemptFailure(
            SessionKey key,
            SessionHandle handle,
            boolean initialized,
            Throwable raw,
            long deadlineNanos,
            boolean allowOperationRetry) {
        boolean withinBudget = System.nanoTime() < deadlineNanos;
        if (!initialized) {
            invalidateSession(key, handle);
            return withinBudget && McpTransportExceptionMapper.isRetryableInitializeFailure(raw);
        }
        if (raw instanceof SessionUnhealthyException) {
            invalidateSession(key, handle);
            return withinBudget;
        }
        if (McpTransportExceptionMapper.isTimeoutFailure(raw)) {
            invalidateSession(key, handle);
            return false;
        }
        if (McpTransportExceptionMapper.isSessionInvalidFailure(raw)) {
            invalidateSession(key, handle);
            return allowOperationRetry && withinBudget;
        }
        if (McpTransportExceptionMapper.shouldInvalidateAfterOperation(raw)) {
            invalidateSession(key, handle);
        }
        return false;
    }

    private void initializeSession(
            SessionHandle handle,
            McpServerConfig config,
            Map<String, String> safeSecrets,
            long deadlineNanos,
            boolean discovery) {
        if (handle.isInitialized()) {
            return;
        }
        synchronized (handle.initLock()) {
            if (handle.isInitialized()) {
                return;
            }
            McpClientAdapter adapter = connector.openClientWithProbe(
                    config, safeSecrets, POOL_REQUEST_TIMEOUT, deadlineNanos, discovery);
            handle.attachAdapter(adapter);
        }
    }

    private void completePendingHealthCheckIfAborted(AcquiredSession acquired) {
        CompletableFuture<Void> future = acquired.healthCheckFuture();
        if (acquired.healthCheckLeader() && future != null && !future.isDone()) {
            acquired.handle().completeHealthCheck(
                    future,
                    0L,
                    new SessionUnhealthyException(
                            new IllegalStateException("MCP health check aborted")));
        }
    }

    private void healthCheck(AcquiredSession acquired, long deadlineNanos, boolean discovery) {
        CompletableFuture<Void> future = acquired.healthCheckFuture();
        if (future == null) {
            return;
        }
        if (!acquired.healthCheckLeader()) {
            awaitHealthCheckFollower(future, deadlineNanos, discovery);
            return;
        }
        SessionHandle handle = acquired.handle();
        long remaining = deadlineNanos - System.nanoTime();
        if (remaining <= 0L) {
            SessionUnhealthyException unhealthy = new SessionUnhealthyException(
                    McpTransportExceptionMapper.timeoutException(discovery));
            handle.completeHealthCheck(future, 0L, unhealthy);
            throw McpTransportExceptionMapper.timeoutException(discovery);
        }
        long healthDeadline = System.nanoTime() + Math.min(remaining, HEALTH_CHECK_TIMEOUT.toNanos());
        try {
            DefaultMcpClientConnector.awaitWithinDeadline(
                    handle.adapter().ping(healthDeadline), healthDeadline, false);
            handle.completeHealthCheck(future, ticker.getAsLong(), null);
        } catch (Exception e) {
            handleLeaderHealthCheckFailure(handle, future, e, deadlineNanos, discovery);
        }
    }

    private void handleLeaderHealthCheckFailure(
            SessionHandle handle,
            CompletableFuture<Void> future,
            Exception error,
            long deadlineNanos,
            boolean discovery) {
        if (McpTransportExceptionMapper.isTimeoutFailure(error) && System.nanoTime() >= deadlineNanos) {
            handle.completeHealthCheck(future, 0L, new SessionUnhealthyException(error));
            throw error instanceof DomainException de
                    ? de
                    : McpTransportExceptionMapper.timeoutException(discovery);
        }
        if (McpTransportExceptionMapper.isMcpMethodNotFound(error)) {
            handle.markPingUnsupported();
            handle.completeHealthCheck(future, ticker.getAsLong(), null);
            return;
        }
        if (McpTransportExceptionMapper.hasCause(error, McpError.class)
                || McpTransportExceptionMapper.hasCause(error, McpException.class)) {
            handle.completeHealthCheck(future, ticker.getAsLong(), null);
            return;
        }
        SessionUnhealthyException unhealthy = new SessionUnhealthyException(error);
        handle.completeHealthCheck(future, 0L, unhealthy);
        throw unhealthy;
    }

    private static void awaitHealthCheckFollower(
            CompletableFuture<Void> future, long deadlineNanos, boolean discovery) {
        long remaining = deadlineNanos - System.nanoTime();
        if (remaining <= 0L) {
            throw McpTransportExceptionMapper.timeoutException(discovery);
        }
        try {
            future.get(remaining, TimeUnit.NANOSECONDS);
        } catch (TimeoutException e) {
            throw McpTransportExceptionMapper.timeoutException(discovery);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new SessionUnhealthyException(e);
        } catch (ExecutionException e) {
            Throwable cause = e.getCause();
            if (cause instanceof RuntimeException runtimeException) {
                throw runtimeException;
            }
            if (cause instanceof Error error) {
                throw error;
            }
            throw new SessionUnhealthyException(cause != null ? cause : e);
        }
    }

    private AcquiredSession acquireSession(SessionKey key, long nowNanos) {
        if (closed) {
            throw new DomainException(HttpStatus.SERVICE_UNAVAILABLE, "mcp_client_closed");
        }
        evictExpiredSessions(nowNanos);
        evictOtherServerConfigs(key);
        List<SessionHandle> toClose = new ArrayList<>();
        AtomicReference<AcquiredSession> acquiredRef = new AtomicReference<>();
        try {
            sessions.compute(
                    key,
                    (ignored, existing) -> {
                        if (closed) {
                            throw new DomainException(
                                    HttpStatus.SERVICE_UNAVAILABLE, "mcp_client_closed");
                        }
                        if (existing != null) {
                            McpSessionHandle.Acquired<McpClientAdapter> raw = existing.tryAcquire(
                                    nowNanos,
                                    idleTimeoutNanos,
                                    ttlNanos,
                                    healthCheckIntervalNanos);
                            AcquiredSession reused = raw != null
                                    ? new AcquiredSession(
                                            (SessionHandle) raw.handle(),
                                            raw.healthCheckLeader(),
                                            raw.healthCheckFuture())
                                    : null;
                            if (reused != null) {
                                acquiredRef.set(reused);
                                return existing;
                            }
                            if (existing.retire()) {
                                toClose.add(existing);
                            }
                        }
                        SessionHandle created = new SessionHandle(nowNanos);
                        acquiredRef.set(new AcquiredSession(created, false, null));
                        return created;
                    });
        } finally {
            closeHandles(toClose);
        }
        enforceMaxSessions(key);
        return acquiredRef.get();
    }

    void evictServerSessions(String serverId) {
        if (serverId == null || serverId.isBlank()) {
            return;
        }
        List<SessionHandle> toClose = new ArrayList<>();
        for (Map.Entry<SessionKey, SessionHandle> entry : sessions.entrySet()) {
            if (serverId.equals(entry.getKey().serverId())
                    && sessions.remove(entry.getKey(), entry.getValue())
                    && entry.getValue().retire()) {
                toClose.add(entry.getValue());
            }
        }
        closeHandles(toClose);
    }

    private void evictOtherServerConfigs(SessionKey key) {
        String serverId = key.serverId();
        if (serverId == null) {
            return;
        }
        List<SessionHandle> toClose = new ArrayList<>();
        for (Map.Entry<SessionKey, SessionHandle> entry : sessions.entrySet()) {
            SessionKey existingKey = entry.getKey();
            if (serverId.equals(existingKey.serverId())
                    && !key.equals(existingKey)
                    && sessions.remove(existingKey, entry.getValue())
                    && entry.getValue().retire()) {
                toClose.add(entry.getValue());
            }
        }
        closeHandles(toClose);
    }

    private void evictExpiredSessions(long nowNanos) {
        List<SessionHandle> toClose = new ArrayList<>();
        for (Map.Entry<SessionKey, SessionHandle> entry : sessions.entrySet()) {
            SessionHandle handle = entry.getValue();
            if (!handle.isExpired(nowNanos, idleTimeoutNanos, ttlNanos)) {
                continue;
            }
            if (sessions.remove(entry.getKey(), handle) && handle.retire()) {
                toClose.add(handle);
            }
        }
        closeHandles(toClose);
    }

    private void enforceMaxSessions(SessionKey keepKey) {
        if (sessions.size() <= poolProperties.maxSessions()) {
            return;
        }
        List<Map.Entry<SessionKey, SessionHandle>> candidates = new ArrayList<>(sessions.entrySet());
        candidates.sort(
                (left, right) -> Long.compare(
                        left.getValue().lastUsedNanos(),
                        right.getValue().lastUsedNanos()));
        List<SessionHandle> toClose = new ArrayList<>();
        for (Map.Entry<SessionKey, SessionHandle> entry : candidates) {
            if (sessions.size() <= poolProperties.maxSessions()) {
                break;
            }
            if (entry.getKey().equals(keepKey) || !entry.getValue().retireIfIdle()) {
                continue;
            }
            sessions.remove(entry.getKey(), entry.getValue());
            toClose.add(entry.getValue());
        }
        closeHandles(toClose);
    }

    private void invalidateSession(SessionKey key, SessionHandle handle) {
        sessions.remove(key, handle);
        if (handle.closeNow()) {
            closeResources(handle);
        }
    }

    private void releaseSession(SessionHandle handle) {
        if (handle.releaseAndCheckClose(ticker.getAsLong())) {
            closeResources(handle);
        }
    }

    private void closeHandles(List<SessionHandle> handles) {
        for (SessionHandle handle : handles) {
            closeResources(handle);
        }
    }

    private void closeResources(SessionHandle handle) {
        McpClientAdapter adapter = handle.detachAdapter();
        if (adapter != null) {
            adapter.close(true);
        }
        closedSessionCounter.incrementAndGet();
    }

    void close() {
        if (closed) {
            return;
        }
        closed = true;
        if (evictionExecutor != null) {
            evictionExecutor.shutdownNow();
        }
        List<SessionHandle> handles = new ArrayList<>();
        for (SessionKey key : new ArrayList<>(sessions.keySet())) {
            SessionHandle handle = sessions.remove(key);
            if (handle != null && handle.closeNow()) {
                handles.add(handle);
            }
        }
        closeHandles(handles);
    }

    int sessionCount() {
        return sessions.size();
    }

    long closedSessionCount() {
        return closedSessionCounter.get();
    }

    void evictExpiredSessions() {
        evictExpiredSessions(ticker.getAsLong());
    }

    private static final class SessionHandle extends McpSessionHandle<McpClientAdapter> {
        SessionHandle(long nowNanos) {
            super(nowNanos);
        }
    }

    private static final class SessionUnhealthyException extends RuntimeException {
        private static final long serialVersionUID = 1L;

        SessionUnhealthyException(Throwable cause) {
            super("MCP session health check failed", cause);
        }
    }

    private record PooledAttempt<T>(T result, Throwable failure, boolean retryable) {
    }

    private record AcquiredSession(
            SessionHandle handle,
            boolean healthCheckLeader,
            CompletableFuture<Void> healthCheckFuture) {
    }

    private record SessionKey(String serverId, String fingerprint) {
        @Override
        public String toString() {
            return "SessionKey[serverId=" + serverId + ", fingerprint=<redacted>]";
        }
    }
}
