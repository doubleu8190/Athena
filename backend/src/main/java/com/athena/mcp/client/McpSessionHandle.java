package com.athena.mcp.client;

import java.util.concurrent.CompletableFuture;

/**
 * MCP 会话池单个句柄的状态机，负责引用计数、健康探测去重与过期/退役判定。
 */
class McpSessionHandle<T> {
    record Acquired<T>(McpSessionHandle<T> handle, boolean healthCheckLeader,
            CompletableFuture<Void> healthCheckFuture) {
    }

    private final Object initLock = new Object();
    private final long createdAtNanos;
    private volatile T adapter;
    private long lastUsedNanos;
    private int activeUses;
    private volatile boolean initialized;
    private volatile boolean pingUnsupported;
    private CompletableFuture<Void> pendingHealthCheck;
    private boolean retired;
    private boolean closed;

    McpSessionHandle(long nowNanos) {
        this.createdAtNanos = nowNanos;
        this.lastUsedNanos = nowNanos;
        this.activeUses = 1;
    }

    Object initLock() {
        return initLock;
    }

    T adapter() {
        return adapter;
    }

    void attachAdapter(T newAdapter) {
        this.adapter = newAdapter;
        this.initialized = true;
    }

    synchronized T detachAdapter() {
        T current = this.adapter;
        this.adapter = null;
        return current;
    }

    synchronized Acquired<T> tryAcquire(
            long nowNanos, long idleNanos, long ttlNanos, long healthIntervalNanos) {
        if (retired || closed) {
            return null;
        }
        if (ttlNanos > 0 && nowNanos - createdAtNanos >= ttlNanos) {
            return null;
        }
        if (activeUses == 0 && idleNanos > 0 && nowNanos - lastUsedNanos >= idleNanos) {
            return null;
        }
        if (pendingHealthCheck != null) {
            activeUses++;
            return new Acquired<>(this, false, pendingHealthCheck);
        }
        if (activeUses == 0
                && initialized
                && !pingUnsupported
                && healthIntervalNanos > 0
                && nowNanos - lastUsedNanos >= healthIntervalNanos) {
            activeUses++;
            CompletableFuture<Void> future = new CompletableFuture<>();
            pendingHealthCheck = future;
            return new Acquired<>(this, true, future);
        }
        activeUses++;
        return new Acquired<>(this, false, null);
    }

    void completeHealthCheck(
            CompletableFuture<Void> future, long nowNanos, Throwable failure) {
        synchronized (this) {
            if (failure == null && nowNanos > 0) {
                lastUsedNanos = nowNanos;
            }
            if (pendingHealthCheck == future) {
                pendingHealthCheck = null;
            }
        }
        if (failure == null) {
            future.complete(null);
        } else {
            future.completeExceptionally(failure);
        }
    }

    boolean isInitialized() {
        return initialized;
    }

    void markPingUnsupported() {
        pingUnsupported = true;
    }

    synchronized boolean isExpired(long nowNanos, long idleNanos, long ttlNanos) {
        if (closed) {
            return true;
        }
        if (ttlNanos > 0 && nowNanos - createdAtNanos >= ttlNanos) {
            return true;
        }
        return idleNanos > 0 && activeUses == 0 && nowNanos - lastUsedNanos >= idleNanos;
    }

    synchronized long lastUsedNanos() {
        return lastUsedNanos;
    }

    synchronized boolean retire() {
        if (closed) {
            return false;
        }
        retired = true;
        if (activeUses == 0) {
            closed = true;
            return true;
        }
        return false;
    }

    synchronized boolean retireIfIdle() {
        if (closed || activeUses > 0) {
            return false;
        }
        retired = true;
        closed = true;
        return true;
    }

    synchronized boolean releaseAndCheckClose(long nowNanos) {
        lastUsedNanos = nowNanos;
        if (activeUses > 0) {
            activeUses--;
        }
        if (retired && activeUses == 0 && !closed) {
            closed = true;
            return true;
        }
        return false;
    }

    synchronized boolean closeNow() {
        retired = true;
        if (closed) {
            return false;
        }
        closed = true;
        return true;
    }
}
