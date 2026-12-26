package com.athena.mcp.client;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.time.Instant;
import java.util.HexFormat;
import java.util.Locale;
import java.util.Map;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * MCP Streamable HTTP 操作人 HMAC-SHA256 网关签名器与请求级线程上下文。
 */
public final class McpIdentitySigner {

    public static final String HEADER_OPERATOR_ID = "X-Athena-Operator-Id";
    public static final String HEADER_TIMESTAMP = "X-Athena-Timestamp";
    public static final String HEADER_SIGNATURE = "X-Athena-Signature";
    public static final String HEADER_IDEMPOTENCY_KEY = "X-Idempotency-Key";
    public static final String SECRET_KEY_SIGNING_SECRET = "X-Athena-Signing-Secret";
    public static final String REACTOR_CONTEXT_OPERATOR_KEY = "athena.mcp.operator_id";
    public static final String REACTOR_CONTEXT_IDEMPOTENCY_KEY = "athena.mcp.idempotency_key";

    private static final String HMAC_ALGORITHM = "HmacSHA256";
    private static final HexFormat HEX_FORMAT = HexFormat.of();
    private static final ThreadLocal<String> CURRENT_OPERATOR_ID = new ThreadLocal<>();
    private static final ThreadLocal<String> CURRENT_IDEMPOTENCY_KEY = new ThreadLocal<>();

    private McpIdentitySigner() {
    }

    public record SignedHeaders(String operatorId, String timestamp, String signature) {
    }

    public static final class ScopedOperator implements AutoCloseable {
        private final String previous;

        private ScopedOperator(String operatorId) {
            this.previous = CURRENT_OPERATOR_ID.get();
            if (operatorId != null && !operatorId.isBlank()) {
                CURRENT_OPERATOR_ID.set(operatorId.trim());
            } else {
                CURRENT_OPERATOR_ID.remove();
            }
        }

        @Override
        public void close() {
            if (previous != null) {
                CURRENT_OPERATOR_ID.set(previous);
            } else {
                CURRENT_OPERATOR_ID.remove();
            }
        }
    }

    public static final class ScopedIdempotencyKey implements AutoCloseable {
        private final String previous;

        private ScopedIdempotencyKey(String idempotencyKey) {
            this.previous = CURRENT_IDEMPOTENCY_KEY.get();
            if (idempotencyKey != null && !idempotencyKey.isBlank()) {
                CURRENT_IDEMPOTENCY_KEY.set(idempotencyKey.trim());
            } else {
                CURRENT_IDEMPOTENCY_KEY.remove();
            }
        }

        @Override
        public void close() {
            if (previous != null) {
                CURRENT_IDEMPOTENCY_KEY.set(previous);
            } else {
                CURRENT_IDEMPOTENCY_KEY.remove();
            }
        }
    }

    public static ScopedOperator bindOperator(String operatorId) {
        return new ScopedOperator(operatorId);
    }

    public static String currentOperatorId() {
        return CURRENT_OPERATOR_ID.get();
    }

    public static ScopedIdempotencyKey bindIdempotencyKey(String idempotencyKey) {
        return new ScopedIdempotencyKey(idempotencyKey);
    }

    public static String currentIdempotencyKey() {
        return CURRENT_IDEMPOTENCY_KEY.get();
    }

    public static String resolveSigningSecret(Map<String, String> serverSecrets, String globalSecret) {
        if (serverSecrets != null) {
            for (Map.Entry<String, String> entry : serverSecrets.entrySet()) {
                if (SECRET_KEY_SIGNING_SECRET.equalsIgnoreCase(entry.getKey())) {
                    String val = entry.getValue();
                    if (val != null && !val.isBlank()) {
                        return val.trim();
                    }
                }
            }
        }
        return (globalSecret != null && !globalSecret.isBlank()) ? globalSecret.trim() : null;
    }

    public static boolean isInternalSecretHeader(String headerName) {
        return headerName != null && SECRET_KEY_SIGNING_SECRET.equalsIgnoreCase(headerName.trim());
    }

    public static String normalizeRoutePath(URI uri) {
        if (uri == null || uri.getRawPath() == null || uri.getRawPath().isBlank()) {
            return "/";
        }
        String path = uri.getRawPath().trim();
        if (!path.startsWith("/")) {
            path = "/" + path;
        }
        while (path.length() > 1 && path.endsWith("/")) {
            path = path.substring(0, path.length() - 1);
        }
        return path;
    }

    public static SignedHeaders sign(
            String secret, String operatorId, String method, String routePath, Instant now) {
        if (secret == null || secret.isBlank()) {
            throw new IllegalArgumentException("identity signing secret must not be blank");
        }
        String opId = operatorId == null ? "" : operatorId.trim();
        if (opId.isEmpty()) {
            throw new IllegalArgumentException("operatorId must not be blank");
        }
        long epochSeconds = (now != null ? now : Instant.now()).getEpochSecond();
        String httpMethod = (method == null || method.isBlank() ? "POST" : method.trim()).toUpperCase(Locale.ROOT);
        String normalizedPath = normalizeRoutePath(URI.create("https://placeholder" + (routePath == null || routePath.isBlank() ? "/" : routePath)));
        String canonical = epochSeconds + ":" + opId + ":" + httpMethod + ":" + normalizedPath;
        try {
            Mac mac = Mac.getInstance(HMAC_ALGORITHM);
            mac.init(new SecretKeySpec(secret.trim().getBytes(StandardCharsets.UTF_8), HMAC_ALGORITHM));
            byte[] digest = mac.doFinal(canonical.getBytes(StandardCharsets.UTF_8));
            return new SignedHeaders(opId, Long.toString(epochSeconds), HEX_FORMAT.formatHex(digest));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("Failed to compute MCP operator HMAC-SHA256 signature", e);
        }
    }
}
