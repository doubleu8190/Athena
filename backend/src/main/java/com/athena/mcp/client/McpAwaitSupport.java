package com.athena.mcp.client;

import com.athena.common.execution.ExecutionControl;
import com.athena.web.DomainException;
import java.time.Duration;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.springframework.http.HttpStatus;
import reactor.core.publisher.Mono;

final class McpAwaitSupport {

    private static final ThreadLocal<ExecutionControl> ACTIVE_CONTROL =
            ThreadLocal.withInitial(() -> ExecutionControl.NONE);

    private McpAwaitSupport() {
    }

    static ExecutionControl currentControl() {
        return ACTIVE_CONTROL.get();
    }

    static AutoCloseable bindScope(ExecutionControl control) {
        ExecutionControl prev = ACTIVE_CONTROL.get();
        ACTIVE_CONTROL.set(control != null ? control : ExecutionControl.NONE);
        return () -> ACTIVE_CONTROL.set(prev);
    }

    static <T> T awaitWithControl(
            Mono<T> operation, Duration remaining, ExecutionControl control, boolean discovery) {
        if (control.isCancelled()) {
            throw new DomainException(HttpStatus.REQUEST_TIMEOUT, "mcp_tool_cancelled");
        }
        CompletableFuture<T> future = operation.toFuture();
        try (AutoCloseable ignored = control.bind(() -> future.cancel(true))) {
            return future.get(Math.max(1L, remaining.toMillis()), TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            future.cancel(true);
            throw new DomainException(
                    HttpStatus.GATEWAY_TIMEOUT,
                    discovery ? "mcp_discovery_timeout" : "mcp_tool_timeout");
        } catch (CancellationException e) {
            throw new DomainException(HttpStatus.REQUEST_TIMEOUT, "mcp_tool_cancelled");
        } catch (InterruptedException e) {
            future.cancel(true);
            if (!control.isCancelled()) {
                Thread.currentThread().interrupt();
            }
            throw new DomainException(HttpStatus.REQUEST_TIMEOUT, "mcp_tool_cancelled");
        } catch (ExecutionException e) {
            Throwable cause = e.getCause();
            if (cause instanceof RuntimeException re) {
                throw re;
            }
            throw new IllegalStateException("MCP call failed", cause);
        } catch (Exception e) {
            if (e instanceof RuntimeException re) {
                throw re;
            }
            throw new IllegalStateException("MCP call failed", e);
        }
    }
}
