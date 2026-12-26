package com.athena.mcp.client;

import com.athena.web.DomainException;
import io.modelcontextprotocol.client.transport.McpHttpClientTransportAuthorizationException;
import io.modelcontextprotocol.modern.McpException;
import io.modelcontextprotocol.modern.client.McpTimeoutException;
import io.modelcontextprotocol.modern.client.transport.McpHttpStatusException;
import io.modelcontextprotocol.spec.McpError;
import io.modelcontextprotocol.spec.McpTransportSessionNotFoundException;
import java.io.EOFException;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.net.ConnectException;
import java.net.SocketTimeoutException;
import java.nio.channels.ClosedChannelException;
import java.util.Locale;
import java.util.concurrent.TimeoutException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;

final class McpTransportExceptionMapper {

    private static final Logger log = LoggerFactory.getLogger(McpTransportExceptionMapper.class);

    private McpTransportExceptionMapper() {
    }

    static DomainException mapAttemptFailure(Throwable raw, boolean discovery) {
        if (raw instanceof DomainException domainException) {
            return domainException;
        }
        return mapTransportException(raw, discovery);
    }

    static DomainException mapTransportException(Throwable ex, boolean discovery) {
        for (Throwable cur = ex; cur != null; cur = cur.getCause()) {
            DomainException mapped = mapSingleCause(cur, discovery);
            if (mapped != null) {
                return mapped;
            }
        }
        if (ex != null) {
            log.warn(
                    "mcp_protocol_failed discovery={} cause={} message={}",
                    discovery,
                    ex.getClass().getName(),
                    ex.getMessage());
        }
        return new DomainException(
                HttpStatus.BAD_GATEWAY,
                discovery ? "mcp_discovery_protocol_failed" : "mcp_tool_protocol_failed");
    }

    private static DomainException mapSingleCause(Throwable cur, boolean discovery) {
        if (cur instanceof DomainException de) {
            return de;
        }
        if (cur instanceof McpHttpClientTransportAuthorizationException authEx) {
            return mapAuthorizationException(authEx);
        }
        if (cur instanceof McpHttpStatusException statusEx) {
            return mapHttpStatusException(statusEx.statusCode());
        }
        if (cur instanceof SocketTimeoutException
                || cur instanceof TimeoutException
                || cur instanceof McpTimeoutException) {
            return timeoutException(discovery);
        }
        DomainException byMessage = mapMessageException(cur.getMessage(), discovery);
        if (byMessage != null) {
            return byMessage;
        }
        if (isTransientIoException(cur)) {
            return transientException(discovery);
        }
        return null;
    }

    private static DomainException mapHttpStatusException(int status) {
        if (status >= 300 && status < 400) {
            return new DomainException(HttpStatus.BAD_GATEWAY, "mcp_redirect_rejected");
        }
        if (status == 401 || status == 403) {
            return new DomainException(HttpStatus.BAD_GATEWAY, "mcp_access_denied");
        }
        return null;
    }

    private static DomainException mapAuthorizationException(
            McpHttpClientTransportAuthorizationException authEx) {
        int status = authEx.getResponseInfo() != null ? authEx.getResponseInfo().statusCode() : 403;
        return mapHttpStatusException(status);
    }

    private static DomainException mapMessageException(String msg, boolean discovery) {
        if (msg == null) {
            return null;
        }
        String lower = msg.toLowerCase(Locale.ROOT);
        if (isRedirectMessage(msg, lower)) {
            return new DomainException(HttpStatus.BAD_GATEWAY, "mcp_redirect_rejected");
        }
        if (isAuthDeniedMessage(lower)) {
            return new DomainException(HttpStatus.BAD_GATEWAY, "mcp_access_denied");
        }
        if (isOversizedMessage(lower)) {
            return new DomainException(
                    HttpStatus.BAD_GATEWAY,
                    discovery ? "mcp_discovery_result_invalid" : "mcp_tool_result_invalid");
        }
        if (lower.contains("timed out") || lower.contains("timeout")) {
            return timeoutException(discovery);
        }
        if (isTransientMessage(lower)) {
            return transientException(discovery);
        }
        return null;
    }

    private static boolean isRedirectMessage(String raw, String lower) {
        return lower.contains("301") || lower.contains("302") || lower.contains("303")
                || lower.contains("307") || lower.contains("308") || lower.contains("redirect")
                || raw.contains("DummyEvent[");
    }

    private static boolean isAuthDeniedMessage(String lower) {
        return lower.contains("401") || lower.contains("403")
                || lower.contains("unauthorized") || lower.contains("forbidden");
    }

    private static boolean isOversizedMessage(String lower) {
        return (lower.contains("max") && lower.contains("size"))
                || (lower.contains("exceed") && lower.contains("bytes"))
                || lower.contains("too large");
    }

    private static boolean isTransientMessage(String lower) {
        return lower.contains("429") || lower.contains("502") || lower.contains("503")
                || lower.contains("504") || lower.contains("connection reset")
                || lower.contains("broken pipe") || lower.contains("connection refused")
                || lower.contains("temporarily unavailable");
    }

    private static boolean isTransientIoException(Throwable cur) {
        return cur instanceof ConnectException
                || cur instanceof EOFException
                || cur instanceof ClosedChannelException
                || (cur instanceof IOException && !(cur instanceof FileNotFoundException));
    }

    static DomainException timeoutException(boolean discovery) {
        return new DomainException(
                HttpStatus.GATEWAY_TIMEOUT,
                discovery ? "mcp_discovery_timeout" : "mcp_tool_timeout");
    }

    static DomainException transientException(boolean discovery) {
        return new DomainException(
                HttpStatus.BAD_GATEWAY,
                discovery ? "mcp_discovery_transient_failed" : "mcp_tool_transient_failed");
    }

    static boolean isRetryableInitializeFailure(Throwable raw) {
        for (Throwable cur = raw; cur != null; cur = cur.getCause()) {
            if (isNonRetryableInitializeCause(cur)) {
                return false;
            }
            if (cur.getMessage() != null && isNonRetryableInitializeMessage(cur.getMessage())) {
                return false;
            }
        }
        return true;
    }

    private static boolean isNonRetryableInitializeCause(Throwable cur) {
        return cur instanceof DomainException
                || cur instanceof McpError
                || cur instanceof McpException
                || cur instanceof McpHttpClientTransportAuthorizationException
                || cur instanceof McpHttpStatusException
                || cur instanceof McpTimeoutException
                || cur instanceof SocketTimeoutException
                || cur instanceof TimeoutException;
    }

    private static boolean isNonRetryableInitializeMessage(String message) {
        String lower = message.toLowerCase(Locale.ROOT);
        return lower.contains("timeout")
                || lower.contains("timed out")
                || isRedirectMessage(message, lower)
                || isAuthDeniedMessage(lower)
                || isOversizedMessage(lower);
    }

    static boolean isSessionInvalidFailure(Throwable raw) {
        for (Throwable cur = raw; cur != null; cur = cur.getCause()) {
            if (cur instanceof DomainException) {
                return false;
            }
            if (cur instanceof McpTransportSessionNotFoundException
                    || cur instanceof ClosedChannelException || cur instanceof EOFException
                    || cur.getClass().getSimpleName().contains("SessionNotFound")) {
                return true;
            }
            if (messageIndicatesSessionInvalid(cur.getMessage())) {
                return true;
            }
        }
        return false;
    }

    private static boolean messageIndicatesSessionInvalid(String message) {
        if (message == null) {
            return false;
        }
        String lower = message.toLowerCase(Locale.ROOT);
        return lower.contains("session not found")
                || lower.contains("session expired")
                || lower.contains("session id not found")
                || lower.contains("invalid session")
                || lower.contains("session terminated")
                || lower.contains("session with server terminated")
                || lower.contains("transport closed")
                || lower.contains("client is closed")
                || lower.contains("connection closed")
                || lower.contains("connection reset")
                || lower.contains("broken pipe")
                || lower.contains("failed to enqueue message")
                || lower.contains("session closed");
    }

    static boolean isTimeoutFailure(Throwable raw) {
        for (Throwable cur = raw; cur != null; cur = cur.getCause()) {
            if (cur instanceof DomainException domainException) {
                if (domainException.getStatus() == HttpStatus.GATEWAY_TIMEOUT
                        || (domainException.getCode() != null
                                && domainException.getCode().contains("timeout"))) {
                    return true;
                }
                continue;
            }
            if (cur instanceof SocketTimeoutException
                    || cur instanceof TimeoutException
                    || cur instanceof McpTimeoutException) {
                return true;
            }
            String message = cur.getMessage();
            if (message != null) {
                String lower = message.toLowerCase(Locale.ROOT);
                if (lower.contains("timed out") || lower.contains("timeout")) {
                    return true;
                }
            }
        }
        return false;
    }

    static boolean shouldInvalidateAfterOperation(Throwable raw) {
        if (raw instanceof DomainException) {
            return false;
        }
        return !hasCause(raw, McpError.class) && !hasCause(raw, McpException.class);
    }

    static boolean isMcpMethodNotFound(Throwable raw) {
        for (Throwable cur = raw; cur != null; cur = cur.getCause()) {
            if (cur instanceof McpError e
                    && e.getJsonRpcError() != null
                    && e.getJsonRpcError().code() == -32601) {
                return true;
            }
            if (cur instanceof McpException e
                    && e.error() != null
                    && Integer.valueOf(-32601).equals(e.error().code())) {
                return true;
            }
            if (cur.getMessage() != null
                    && cur.getMessage().toLowerCase(Locale.ROOT).contains("method not found")) {
                return true;
            }
        }
        return false;
    }

    static boolean hasCause(Throwable raw, Class<? extends Throwable> type) {
        for (Throwable cur = raw; cur != null; cur = cur.getCause()) {
            if (type.isInstance(cur)) {
                return true;
            }
        }
        return false;
    }
}
