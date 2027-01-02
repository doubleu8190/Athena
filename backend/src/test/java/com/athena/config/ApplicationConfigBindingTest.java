package com.athena.config;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.athena.common.enums.IdentitySpoofingPolicy;
import com.athena.common.enums.SandboxMode;
import com.athena.config.properties.EmbeddingProperties;
import com.athena.config.properties.GuardrailsProperties;
import com.athena.config.properties.HttpClientProperties;
import com.athena.config.properties.KnowledgeWorkerProperties;
import com.athena.config.properties.McpProperties;
import com.athena.config.properties.OcrProperties;
import com.athena.config.properties.OtlpTracingProperties;
import com.athena.config.properties.RagExecutionProperties;
import com.athena.config.properties.RedisProperties;
import com.athena.config.properties.RerankProperties;
import com.athena.config.properties.RunWorkerProperties;
import com.athena.config.properties.SandboxProperties;
import com.athena.config.properties.SecurityProperties;
import com.athena.config.properties.SkillProperties;
import com.athena.config.properties.StorageProperties;
import java.io.IOException;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.PropertySource;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.io.ClassPathResource;

class ApplicationConfigBindingTest {

    private static <T> T bindOrDefault(Binder binder, String prefix, Class<T> type, T fallback) {
        return binder.bind(prefix, type).orElse(fallback);
    }

    @Test
    void applicationYmlBindsDefaultPropertiesWithoutEnvironmentVariables() throws IOException {
        StandardEnvironment env = loadEnvironmentWithApplicationYml(Map.of());

        assertEquals(
                "jdbc:postgresql://127.0.0.1:5432/athena",
                env.getProperty("spring.datasource.url"));
        assertEquals("athena_dev", env.getProperty("spring.datasource.username"));
        String dbPassword = env.getProperty("spring.datasource.password");
        assertTrue(dbPassword != null && !dbPassword.isBlank());
        assertEquals("20", env.getProperty("spring.datasource.hikari.maximum-pool-size"));
        assertEquals("5", env.getProperty("spring.datasource.hikari.minimum-idle"));
        assertEquals("10000", env.getProperty("spring.datasource.hikari.connection-timeout"));
        assertEquals("30000", env.getProperty("spring.datasource.hikari.leak-detection-threshold"));
        assertEquals("redis://127.0.0.1:6379/0", env.getProperty("spring.data.redis.url"));

        Binder binder = Binder.get(env);
        AthenaProperties props = binder.bind("athena", AthenaProperties.class).get();
        RedisProperties redis = bindOrDefault(binder, "athena.redis", RedisProperties.class, RedisProperties.defaults());
        McpProperties mcp = bindOrDefault(binder, "athena.mcp", McpProperties.class, McpProperties.defaults());
        SandboxProperties sandbox = bindOrDefault(binder, "athena.sandbox", SandboxProperties.class, SandboxProperties.defaults());
        StorageProperties storage = bindOrDefault(binder, "athena.storage", StorageProperties.class, StorageProperties.defaults());
        EmbeddingProperties embedding = bindOrDefault(binder, "athena.embedding", EmbeddingProperties.class, EmbeddingProperties.defaults());
        RerankProperties rerank = bindOrDefault(binder, "athena.rerank", RerankProperties.class, RerankProperties.defaults());
        OcrProperties ocr = bindOrDefault(binder, "athena.ocr", OcrProperties.class, OcrProperties.defaults());
        RunWorkerProperties runWorker = bindOrDefault(binder, "athena.workers.run", RunWorkerProperties.class, RunWorkerProperties.defaults());
        KnowledgeWorkerProperties knowledgeWorker = bindOrDefault(binder, "athena.workers.knowledge", KnowledgeWorkerProperties.class, KnowledgeWorkerProperties.defaults());
        GuardrailsProperties guardrails = bindOrDefault(binder, "athena.guardrails", GuardrailsProperties.class, GuardrailsProperties.defaults());
        HttpClientProperties httpClient = bindOrDefault(binder, "athena.http-client", HttpClientProperties.class, HttpClientProperties.defaults());
        SecurityProperties security = bindOrDefault(binder, "athena.security", SecurityProperties.class, SecurityProperties.defaults());
        OtlpTracingProperties otlp = bindOrDefault(binder, "athena.observability.otlp", OtlpTracingProperties.class, OtlpTracingProperties.defaults());
        RagExecutionProperties rag = bindOrDefault(binder, "athena.rag", RagExecutionProperties.class, TestProperties.ragExecution());

        assertEquals("development", props.getEnv());
        assertFalse(props.isCookieSecure());
        assertFalse(props.isAuthMockEnabled());
        assertEquals("redis://127.0.0.1:6379/0", redis.url());
        assertTrue(mcp.secretKey() != null && !mcp.secretKey().isBlank());
        assertEquals(SandboxMode.LOCAL, sandbox.mode());
        assertEquals("http://127.0.0.1:8090", sandbox.endpoint());
        assertTrue(sandbox.authToken() != null && !sandbox.authToken().isBlank());
        assertEquals(60, sandbox.timeoutSeconds());
        assertEquals("127.0.0.1:9000", storage.endpoint());
        assertEquals("athena_minio", storage.accessKey());
        assertTrue(storage.secretKey() != null && !storage.secretKey().isBlank());
        assertEquals("athena-storage-dev", storage.bucket());
        assertFalse(storage.secure());
        assertEquals("http://127.0.0.1:11435/v1", embedding.baseUrl());
        assertEquals("bge-m3", embedding.model());
        assertEquals(1024, embedding.dimensions());
        assertEquals("http://127.0.0.1:11436/v1", rerank.baseUrl());
        assertEquals("qllama/bge-reranker-v2-m3", rerank.model());
        assertEquals(0.82, rerank.minScore());
        assertEquals(RerankProperties.ScoreNormalization.SIGMOID, rerank.scoreNormalization());
        assertEquals("http://127.0.0.1:8095", ocr.baseUrl());
        assertTrue(ocr.apiKey() != null && !ocr.apiKey().isBlank());
        assertEquals(120.0, ocr.timeoutSeconds());
        assertEquals(50, runWorker.subagentDefaultMaxLlmRequests());
        assertEquals(0.35, knowledgeWorker.semanticMinScore());
        assertTrue(guardrails.enabled());
        assertEquals(128, httpClient.maxRequests());
        assertEquals(64, httpClient.maxRequestsPerHost());
        assertEquals(64, httpClient.maxIdleConnections());
        assertEquals(5L, httpClient.keepAliveDurationMinutes());
        assertEquals(15L, httpClient.connectTimeoutSeconds());
        assertEquals(30L, httpClient.writeTimeoutSeconds());
        assertEquals(60L, httpClient.readTimeoutSeconds());
        assertTrue(httpClient.retryOnConnectionFailure());
        assertEquals(IdentitySpoofingPolicy.OVERRIDE, security.identitySpoofingPolicy());
        assertEquals("employee_no", security.identityBoundParams().get("operator_id"));
        assertEquals("employee_no", security.identityBoundParams().get("operator_no"));
        assertFalse(otlp.enabled());
        assertEquals("http://localhost:3000/api/public/otel/v1/traces", otlp.endpoint());
        assertEquals("athena-backend", otlp.serviceName());
        assertEquals(3000, otlp.timeoutMs());
        assertEquals(64, otlp.maxInFlightExports());
        assertEquals(120L, rag.executionTimeoutSeconds());
        assertEquals(16, rag.maxConcurrentExecutions());
        assertEquals(30L, rag.recallTimeoutSeconds());
        assertEquals(64, rag.maxConcurrentRecallTasks());
        assertEquals("INFO", env.getProperty("logging.level.com.athena"));
    }

    @Test
    void applicationYmlResolvesEnvironmentVariablesIntoSpringAndAthenaProperties()
            throws IOException {
        StandardEnvironment env =
                loadEnvironmentWithApplicationYml(
                        Map.ofEntries(
                                Map.entry(
                                        "ATHENA_DATABASE_URL",
                                        "jdbc:postgresql://db.internal:5432/athena?sslmode=require"),
                                Map.entry("ATHENA_DATABASE_USERNAME", "athena_user"),
                                Map.entry("ATHENA_DATABASE_PASSWORD", "p@ssword"),
                                Map.entry("ATHENA_DATABASE_POOL_SIZE", "16"),
                                Map.entry("ATHENA_DATABASE_MIN_IDLE", "4"),
                                Map.entry("ATHENA_DATABASE_CONNECTION_TIMEOUT_MS", "8000"),
                                Map.entry("ATHENA_DATABASE_LEAK_DETECTION_MS", "0"),
                                Map.entry("ATHENA_REDIS_URL", "redis://redis.internal:6379/1"),
                                Map.entry("ATHENA_STORAGE_ENDPOINT", "minio.internal:9000"),
                                Map.entry("ATHENA_STORAGE_ACCESS_KEY", "ak"),
                                Map.entry("ATHENA_STORAGE_SECRET_KEY", "sk"),
                                Map.entry("ATHENA_STORAGE_BUCKET", "athena-private"),
                                Map.entry("ATHENA_STORAGE_SECURE", "false"),
                                Map.entry("ATHENA_RUN_SUBAGENT_DEFAULT_MAX_LLM_REQUESTS", "12"),
                                Map.entry("ATHENA_SKILL_PYTHON_EXECUTABLE", "/usr/bin/python3"),
                                Map.entry("ATHENA_SKILL_TEMP_ROOT", "/tmp/athena-skills"),
                                Map.entry("ATHENA_SANDBOX_MODE", "remote"),
                                Map.entry("ATHENA_SANDBOX_ENDPOINT", "http://sandbox-gateway:8090"),
                                Map.entry("ATHENA_SANDBOX_AUTH_TOKEN", "sbx-token"),
                                Map.entry("ATHENA_SANDBOX_TOOL_ENABLED", "true"),
                                Map.entry("ATHENA_SANDBOX_TOOL_REQUIRES_APPROVAL", "false"),
                                Map.entry("ATHENA_SANDBOX_TIMEOUT_SECONDS", "90"),
                                Map.entry("ATHENA_SANDBOX_MAX_TIMEOUT_SECONDS", "240"),
                                Map.entry("ATHENA_SANDBOX_MAX_ARTIFACTS_TOTAL_BYTES", "67108864"),
                                Map.entry("ATHENA_SANDBOX_MAX_ARTIFACT_BYTES", "20971520"),
                                Map.entry("ATHENA_SANDBOX_MAX_ARTIFACTS", "12"),
                                Map.entry("ATHENA_RERANK_BASE_URL", "https://rerank.internal/v1"),
                                Map.entry("ATHENA_RERANK_API_KEY", "sk-rerank"),
                                Map.entry("ATHENA_RERANK_MODEL", "BAAI/bge-reranker-v2-m3"),
                                Map.entry("ATHENA_RERANK_CANDIDATE_LIMIT", "40"),
                                Map.entry("ATHENA_RERANK_MIN_SCORE", "0.25"),
                                Map.entry("ATHENA_RERANK_SCORE_NORMALIZATION", "none"),
                                Map.entry("ATHENA_RERANK_TIMEOUT_SECONDS", "12.5"),
                                Map.entry("ATHENA_RERANK_MAX_RETRIES", "2"),
                                Map.entry("ATHENA_HTTP_CLIENT_MAX_REQUESTS", "256"),
                                Map.entry("ATHENA_HTTP_CLIENT_MAX_REQUESTS_PER_HOST", "96"),
                                Map.entry("ATHENA_HTTP_CLIENT_CONNECT_TIMEOUT_SECONDS", "20"),
                                Map.entry("ATHENA_HTTP_CLIENT_RETRY_ON_CONNECTION_FAILURE", "false"),
                                Map.entry("ATHENA_OTLP_ENABLED", "true"),
                                Map.entry("ATHENA_OTLP_ENDPOINT", "http://otel.internal:4318/v1/traces"),
                                Map.entry("ATHENA_OTLP_AUTHORIZATION_HEADER", "Bearer otlp-key"),
                                Map.entry("ATHENA_OTLP_SERVICE_NAME", "athena-prod"),
                                Map.entry("ATHENA_OTLP_TIMEOUT_MS", "5000"),
                                Map.entry("ATHENA_OTLP_MAX_IN_FLIGHT_EXPORTS", "128"),
                                Map.entry("ATHENA_RAG_EXECUTION_TIMEOUT_SECONDS", "90"),
                                Map.entry("ATHENA_RAG_MAX_CONCURRENT_EXECUTIONS", "8"),
                                Map.entry("ATHENA_RAG_RECALL_TIMEOUT_SECONDS", "15"),
                                Map.entry("ATHENA_RAG_MAX_CONCURRENT_RECALL_TASKS", "32"),
                                Map.entry("ATHENA_LOG_LEVEL", "DEBUG")));

        assertEquals(
                "jdbc:postgresql://db.internal:5432/athena?sslmode=require",
                env.getProperty("spring.datasource.url"));
        assertEquals("athena_user", env.getProperty("spring.datasource.username"));
        assertEquals("p@ssword", env.getProperty("spring.datasource.password"));
        assertEquals("16", env.getProperty("spring.datasource.hikari.maximum-pool-size"));
        assertEquals("4", env.getProperty("spring.datasource.hikari.minimum-idle"));
        assertEquals("8000", env.getProperty("spring.datasource.hikari.connection-timeout"));
        assertEquals("0", env.getProperty("spring.datasource.hikari.leak-detection-threshold"));
        assertEquals("redis://redis.internal:6379/1", env.getProperty("spring.data.redis.url"));

        Binder binder = Binder.get(env);
        RedisProperties redis = binder.bind("athena.redis", RedisProperties.class).get();
        StorageProperties storage = binder.bind("athena.storage", StorageProperties.class).get();
        RunWorkerProperties runWorker = binder.bind("athena.workers.run", RunWorkerProperties.class).get();
        McpProperties mcp = binder.bind("athena.mcp", McpProperties.class).get();
        SkillProperties skill = binder.bind("athena.skill", SkillProperties.class).get();
        SandboxProperties sandbox = binder.bind("athena.sandbox", SandboxProperties.class).get();
        RerankProperties rerank = binder.bind("athena.rerank", RerankProperties.class).get();
        HttpClientProperties httpClient = binder.bind("athena.http-client", HttpClientProperties.class).get();
        OtlpTracingProperties otlp = binder.bind("athena.observability.otlp", OtlpTracingProperties.class).get();
        RagExecutionProperties rag = binder.bind("athena.rag", RagExecutionProperties.class).get();

        assertEquals("redis://redis.internal:6379/1", redis.url());
        assertEquals("minio.internal:9000", storage.endpoint());
        assertEquals("athena-private", storage.bucket());
        assertFalse(storage.secure());
        assertEquals(12, runWorker.subagentDefaultMaxLlmRequests());
        assertEquals("/usr/bin/python3", skill.pythonExecutable());
        assertEquals("/tmp/athena-skills", skill.tempRoot());
        assertEquals(SandboxMode.REMOTE, sandbox.mode());
        assertEquals("http://sandbox-gateway:8090", sandbox.endpoint());
        assertEquals("sbx-token", sandbox.authToken());
        assertTrue(sandbox.toolEnabled());
        assertFalse(sandbox.toolRequiresApproval());
        assertEquals(90, sandbox.timeoutSeconds());
        assertEquals(240, sandbox.maxTimeoutSeconds());
        assertEquals(67108864L, sandbox.maxArtifactsTotalBytes());
        assertEquals(20971520L, sandbox.maxArtifactBytes());
        assertEquals(12, sandbox.maxArtifacts());
        assertEquals("https://rerank.internal/v1", rerank.baseUrl());
        assertEquals("sk-rerank", rerank.apiKey());
        assertEquals("BAAI/bge-reranker-v2-m3", rerank.model());
        assertEquals(40, rerank.candidateLimit());
        assertEquals(0.25, rerank.minScore());
        assertEquals(RerankProperties.ScoreNormalization.NONE, rerank.scoreNormalization());
        assertEquals(12.5, rerank.timeoutSeconds());
        assertEquals(2, rerank.maxRetries());
        assertEquals(256, httpClient.maxRequests());
        assertEquals(96, httpClient.maxRequestsPerHost());
        assertEquals(20L, httpClient.connectTimeoutSeconds());
        assertFalse(httpClient.retryOnConnectionFailure());
        assertTrue(otlp.enabled());
        assertEquals("http://otel.internal:4318/v1/traces", otlp.endpoint());
        assertEquals("Bearer otlp-key", otlp.authorizationHeader());
        assertEquals("athena-prod", otlp.serviceName());
        assertEquals(5000, otlp.timeoutMs());
        assertEquals(128, otlp.maxInFlightExports());
        assertEquals(90L, rag.executionTimeoutSeconds());
        assertEquals(8, rag.maxConcurrentExecutions());
        assertEquals(15L, rag.recallTimeoutSeconds());
        assertEquals(32, rag.maxConcurrentRecallTasks());
        assertEquals("DEBUG", env.getProperty("logging.level.com.athena"));
    }

    @Test
    void athenaHostOverridesAllDefaultServiceEndpoints() throws IOException {
        StandardEnvironment env =
                loadEnvironmentWithApplicationYml(Map.of("ATHENA_HOST", "host.docker.internal"));

        assertEquals(
                "jdbc:postgresql://host.docker.internal:5432/athena",
                env.getProperty("spring.datasource.url"));
        assertEquals(
                "redis://host.docker.internal:6379/0", env.getProperty("spring.data.redis.url"));

        Binder binder = Binder.get(env);
        assertEquals(
                "redis://host.docker.internal:6379/0",
                binder.bind("athena.redis", RedisProperties.class).get().url());
        assertEquals(
                "http://host.docker.internal:8090",
                binder.bind("athena.sandbox", SandboxProperties.class).get().endpoint());
        assertEquals(
                "host.docker.internal:9000",
                binder.bind("athena.storage", StorageProperties.class).get().endpoint());
        assertEquals(
                "http://host.docker.internal:11435/v1",
                binder.bind("athena.embedding", EmbeddingProperties.class).get().baseUrl());
        assertEquals(
                "http://host.docker.internal:11436/v1",
                binder.bind("athena.rerank", RerankProperties.class).get().baseUrl());
        assertEquals(
                "http://host.docker.internal:8095",
                binder.bind("athena.ocr", OcrProperties.class).get().baseUrl());
    }

    private static StandardEnvironment loadEnvironmentWithApplicationYml(
            Map<String, Object> envOverrides) throws IOException {
        StandardEnvironment env = new StandardEnvironment() {
            @Override
            public Map<String, Object> getSystemEnvironment() {
                return Map.of();
            }

            @Override
            public Map<String, Object> getSystemProperties() {
                return Map.of();
            }
        };
        if (!envOverrides.isEmpty()) {
            env.getPropertySources().addFirst(new MapPropertySource("testEnv", envOverrides));
        }
        List<PropertySource<?>> yamlSources =
                new YamlPropertySourceLoader()
                        .load("application.yml", new ClassPathResource("application.yml"));
        for (PropertySource<?> source : yamlSources) {
            env.getPropertySources().addLast(source);
        }
        return env;
    }
}
