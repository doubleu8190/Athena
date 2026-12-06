package com.athena.config;

import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.env.EnvironmentPostProcessor;
import org.springframework.core.Ordered;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.MapPropertySource;
import org.springframework.util.StringUtils;

/**
 * 环境变量后置处理器：将 Athena 部署使用的 ATHENA_* 环境变量映射为 Spring Boot 与 athena.* 配置属性。
 *
 * <p>核心职责包括将 postgresql:// / postgres:// URL 转换为 JDBC URL，
 * 并提取内嵌凭据、映射 Redis、认证、Feishu SSO、MCP 密钥及日志级别等配置。
 */
public class AthenaEnvironmentPostProcessor implements EnvironmentPostProcessor, Ordered {

    private static final String PROPERTY_SOURCE_NAME = "athenaEnvironmentMappings";

    @Override
    public void postProcessEnvironment(ConfigurableEnvironment environment, SpringApplication application) {
        Map<String, Object> mapped = new LinkedHashMap<>();

        // 1. 数据库连接与连接池映射
        String databaseUrl = trimToNull(environment.getProperty("ATHENA_DATABASE_URL"));
        if (databaseUrl != null) {
            JdbcUrlComponents jdbc = parseDatabaseUrl(databaseUrl);
            mapped.put("spring.datasource.url", jdbc.jdbcUrl());
            if (jdbc.username() != null) {
                mapped.put("spring.datasource.username", jdbc.username());
            }
            if (jdbc.password() != null) {
                mapped.put("spring.datasource.password", jdbc.password());
            }
        }
        String poolSize = trimToNull(environment.getProperty("ATHENA_DATABASE_POOL_SIZE"));
        if (poolSize != null) {
            mapped.put("spring.datasource.hikari.maximum-pool-size", poolSize);
        }

        // 2. Redis 连接映射
        String redisUrl = trimToNull(environment.getProperty("ATHENA_REDIS_URL"));
        if (redisUrl != null) {
            mapped.put("spring.data.redis.url", redisUrl);
            mapped.put("athena.redis.url", redisUrl);
        }

        // 3. 运行环境与安全开关映射
        putIfPresent(environment, mapped, "ATHENA_ENV", "athena.env");
        putIfPresent(environment, mapped, "ATHENA_COOKIE_SECURE", "athena.cookie-secure");
        putIfPresent(environment, mapped, "ATHENA_PUBLIC_ORIGIN", "athena.public-origin");
        putIfPresent(environment, mapped, "ATHENA_AUTH_MOCK_ENABLED", "athena.auth-mock-enabled");

        // 4. 飞书 SSO 配置映射
        putIfPresent(environment, mapped, "ATHENA_FEISHU_ENABLED", "athena.feishu.enabled");
        putIfPresent(environment, mapped, "ATHENA_FEISHU_APP_ID", "athena.feishu.app-id");
        putIfPresent(environment, mapped, "ATHENA_FEISHU_APP_SECRET", "athena.feishu.app-secret");
        putIfPresent(environment, mapped, "ATHENA_FEISHU_REDIRECT_URI", "athena.feishu.redirect-uri");

        // 5. MCP / LLM 加密主密钥配置映射
        putIfPresent(environment, mapped, "ATHENA_MCP_SECRET_KEY", "athena.mcp.secret-key");
        putIfPresent(environment, mapped, "ATHENA_MCP_SECRET_KEY_VERSION", "athena.mcp.secret-key-version");
        putIfPresent(environment, mapped, "ATHENA_MCP_STDIO_BASE_ENV_NAMES", "athena.mcp.stdio-base-env-names");

        // 5.1 Skill 与沙盒执行环境配置映射
        putIfPresent(environment, mapped, "ATHENA_SKILL_PYTHON_EXECUTABLE", "athena.skill.python-executable");
        putIfPresent(environment, mapped, "ATHENA_SKILL_TEMP_ROOT", "athena.skill.temp-root");
        putIfPresent(environment, mapped, "ATHENA_SANDBOX_MODE", "athena.sandbox.mode");
        putIfPresent(environment, mapped, "ATHENA_SANDBOX_ENDPOINT", "athena.sandbox.endpoint");
        putIfPresent(environment, mapped, "ATHENA_SANDBOX_AUTH_TOKEN", "athena.sandbox.auth-token");
        putIfPresent(environment, mapped, "ATHENA_SANDBOX_TOOL_ENABLED", "athena.sandbox.tool-enabled");
        putIfPresent(environment, mapped, "ATHENA_SANDBOX_TOOL_REQUIRES_APPROVAL", "athena.sandbox.tool-requires-approval");
        putIfPresent(environment, mapped, "ATHENA_SANDBOX_TIMEOUT_SECONDS", "athena.sandbox.timeout-seconds");
        putIfPresent(environment, mapped, "ATHENA_SANDBOX_MAX_TIMEOUT_SECONDS", "athena.sandbox.max-timeout-seconds");
        putIfPresent(environment, mapped, "ATHENA_SANDBOX_MAX_ARTIFACTS_TOTAL_BYTES", "athena.sandbox.max-artifacts-total-bytes");
        putIfPresent(environment, mapped, "ATHENA_SANDBOX_MAX_ARTIFACT_BYTES", "athena.sandbox.max-artifact-bytes");
        putIfPresent(environment, mapped, "ATHENA_SANDBOX_MAX_ARTIFACTS", "athena.sandbox.max-artifacts");

        // 6. 知识库、Embedding 与 Worker 配置映射
        putIfPresent(environment, mapped, "ATHENA_KNOWLEDGE_SEMANTIC_MIN_SCORE", "athena.workers.knowledge.semantic-min-score");
        putIfPresent(environment, mapped, "ATHENA_KNOWLEDGE_OCR_CACHE_ROOT", "athena.workers.knowledge.ocr-cache-root");
        putIfPresent(environment, mapped, "ATHENA_KNOWLEDGE_OWNER_CONCURRENCY", "athena.workers.knowledge.owner-concurrency");
        putIfPresent(environment, mapped, "ATHENA_KNOWLEDGE_WORKER_CONCURRENCY", "athena.workers.knowledge.worker-concurrency");
        putIfPresent(environment, mapped, "ATHENA_EMBEDDING_BASE_URL", "athena.embedding.base-url");
        putIfPresent(environment, mapped, "ATHENA_EMBEDDING_API_KEY", "athena.embedding.api-key");
        putIfPresent(environment, mapped, "ATHENA_EMBEDDING_MODEL", "athena.embedding.model");
        putIfPresent(environment, mapped, "ATHENA_EMBEDDING_DIMENSIONS", "athena.embedding.dimensions");
        putIfPresent(environment, mapped, "ATHENA_EMBEDDING_SEND_DIMENSIONS", "athena.embedding.send-dimensions");
        putIfPresent(environment, mapped, "ATHENA_EMBEDDING_TIMEOUT_SECONDS", "athena.embedding.timeout-seconds");
        putIfPresent(environment, mapped, "ATHENA_EMBEDDING_BATCH_SIZE", "athena.embedding.batch-size");
        putIfPresent(environment, mapped, "ATHENA_RERANK_BASE_URL", "athena.rerank.base-url");
        putIfPresent(environment, mapped, "ATHENA_RERANK_API_KEY", "athena.rerank.api-key");
        putIfPresent(environment, mapped, "ATHENA_RERANK_MODEL", "athena.rerank.model");
        putIfPresent(environment, mapped, "ATHENA_RERANK_CANDIDATE_LIMIT", "athena.rerank.candidate-limit");
        putIfPresent(environment, mapped, "ATHENA_RERANK_MIN_SCORE", "athena.rerank.min-score");
        putIfPresent(environment, mapped, "ATHENA_RERANK_TIMEOUT_SECONDS", "athena.rerank.timeout-seconds");
        putIfPresent(environment, mapped, "ATHENA_RERANK_MAX_RETRIES", "athena.rerank.max-retries");
        putIfPresent(environment, mapped, "ATHENA_OCR_BASE_URL", "athena.ocr.base-url");
        putIfPresent(environment, mapped, "ATHENA_OCR_API_KEY", "athena.ocr.api-key");
        putIfPresent(environment, mapped, "ATHENA_OCR_TIMEOUT_SECONDS", "athena.ocr.timeout-seconds");
        putIfPresent(environment, mapped, "ATHENA_OCR_MAX_PAGES_PER_BATCH", "athena.ocr.max-pages-per-batch");
        putIfPresent(environment, mapped, "ATHENA_OCR_MIN_TEXT_CHARS", "athena.ocr.min-text-chars");

        // 7. 统一单桶对象存储配置映射
        putIfPresent(environment, mapped, "ATHENA_STORAGE_ENDPOINT", "athena.storage.endpoint");
        putIfPresent(environment, mapped, "ATHENA_STORAGE_ACCESS_KEY", "athena.storage.access-key");
        putIfPresent(environment, mapped, "ATHENA_STORAGE_SECRET_KEY", "athena.storage.secret-key");
        putIfPresent(environment, mapped, "ATHENA_STORAGE_BUCKET", "athena.storage.bucket");
        putIfPresent(environment, mapped, "ATHENA_STORAGE_SECURE", "athena.storage.secure");

        // 8. Run Worker 调度与工具执行配置映射
        putIfPresent(environment, mapped, "ATHENA_RUN_WORKER_CONCURRENCY", "athena.workers.run.worker-concurrency");
        putIfPresent(environment, mapped, "ATHENA_RUN_LEASE_SECONDS", "athena.workers.run.lease-seconds");
        putIfPresent(environment, mapped, "ATHENA_RUN_HEARTBEAT_SECONDS", "athena.workers.run.heartbeat-seconds");
        putIfPresent(environment, mapped, "ATHENA_RUN_EXECUTION_SECONDS", "athena.workers.run.execution-seconds");
        putIfPresent(environment, mapped, "ATHENA_RUN_CANCEL_POLL_SECONDS", "athena.workers.run.cancel-poll-seconds");
        putIfPresent(environment, mapped, "ATHENA_RUN_QUEUE_POLL_SECONDS", "athena.workers.run.queue-poll-seconds");
        putIfPresent(environment, mapped, "ATHENA_RUN_RECLAIM_SECONDS", "athena.workers.run.reclaim-seconds");
        putIfPresent(environment, mapped, "ATHENA_RUN_TOOL_TIMEOUT_SECONDS", "athena.workers.run.tool-timeout-seconds");
        putIfPresent(environment, mapped, "ATHENA_RUN_TOOL_CONCURRENCY", "athena.workers.run.tool-concurrency");

        // 9. 日志级别映射
        String logLevel = trimToNull(environment.getProperty("ATHENA_LOG_LEVEL"));
        if (logLevel != null) {
            mapped.put("logging.level.com.athena", logLevel.toUpperCase());
        }

        if (!mapped.isEmpty()) {
            environment.getPropertySources().addFirst(new MapPropertySource(PROPERTY_SOURCE_NAME, mapped));
        }
    }

    @Override
    public int getOrder() {
        return Ordered.LOWEST_PRECEDENCE;
    }

    /**
     * 将 postgresql:// 或 postgres:// 转换为 jdbc:postgresql://，并分离 userInfo 与 query 参数。
     */
    static JdbcUrlComponents parseDatabaseUrl(String rawUrl) {
        String normalized = rawUrl.trim();
        if (normalized.startsWith("jdbc:postgresql://")) {
            return new JdbcUrlComponents(normalized, null, null);
        }
        String withoutScheme;
        if (normalized.startsWith("postgres://")) {
            withoutScheme = "postgresql://" + normalized.substring("postgres://".length());
        } else if (normalized.startsWith("postgresql://")) {
            withoutScheme = normalized;
        } else {
            throw new IllegalArgumentException("athena_database_url_invalid");
        }

        URI uri = URI.create(withoutScheme);
        String host = uri.getHost();
        if (!StringUtils.hasText(host)) {
            throw new IllegalArgumentException("athena_database_url_invalid");
        }
        int port = uri.getPort();
        String path = uri.getRawPath();
        String query = uri.getRawQuery();

        StringBuilder jdbc = new StringBuilder("jdbc:postgresql://").append(host);
        if (port > 0) {
            jdbc.append(':').append(port);
        }
        jdbc.append(StringUtils.hasText(path) ? path : "/");
        if (StringUtils.hasText(query)) {
            jdbc.append('?').append(query);
        }

        String username = null;
        String password = null;
        String rawUserInfo = uri.getRawUserInfo();
        if (StringUtils.hasText(rawUserInfo)) {
            int colonIdx = rawUserInfo.indexOf(':');
            if (colonIdx >= 0) {
                username = URLDecoder.decode(rawUserInfo.substring(0, colonIdx), StandardCharsets.UTF_8);
                password = URLDecoder.decode(rawUserInfo.substring(colonIdx + 1), StandardCharsets.UTF_8);
            } else {
                username = URLDecoder.decode(rawUserInfo, StandardCharsets.UTF_8);
            }
        }
        return new JdbcUrlComponents(jdbc.toString(), username, password);
    }

    private static void putIfPresent(
            ConfigurableEnvironment environment,
            Map<String, Object> target,
            String envKey,
            String propKey) {
        String value = trimToNull(environment.getProperty(envKey));
        if (value != null) {
            target.put(propKey, value);
        }
    }

    private static String trimToNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    record JdbcUrlComponents(String jdbcUrl, String username, String password) {}
}
