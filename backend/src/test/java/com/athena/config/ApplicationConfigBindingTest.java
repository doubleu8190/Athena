package com.athena.config;

import com.athena.sandbox.enums.SandboxMode;
import com.athena.security.enums.IdentitySpoofingPolicy;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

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

    @Test
    void applicationYmlBindsDefaultPropertiesWithoutEnvironmentVariables() throws IOException {
        StandardEnvironment env = loadEnvironmentWithApplicationYml(Map.of());

        assertEquals(
                "jdbc:postgresql://127.0.0.1:5432/athena",
                env.getProperty("spring.datasource.url"));
        assertEquals("athena_dev", env.getProperty("spring.datasource.username"));
        String dbPassword = env.getProperty("spring.datasource.password");
        assertTrue(dbPassword != null && !dbPassword.isBlank());
        assertEquals("5", env.getProperty("spring.datasource.hikari.maximum-pool-size"));
        assertEquals("redis://127.0.0.1:6379/0", env.getProperty("spring.data.redis.url"));

        AthenaProperties props = Binder.get(env).bind("athena", AthenaProperties.class).get();

        assertEquals("development", props.getEnv());
        assertFalse(props.isCookieSecure());
        assertFalse(props.isAuthMockEnabled());
        assertEquals("redis://127.0.0.1:6379/0", props.getRedis().getUrl());
        assertTrue(
                props.getMcp().getSecretKey() != null && !props.getMcp().getSecretKey().isBlank());
        assertEquals(SandboxMode.LOCAL, props.getSandbox().getMode());
        assertEquals("http://127.0.0.1:8090", props.getSandbox().getEndpoint());
        assertTrue(
                props.getSandbox().getAuthToken() != null
                        && !props.getSandbox().getAuthToken().isBlank());
        assertEquals(60, props.getSandbox().getTimeoutSeconds());
        assertEquals("127.0.0.1:9000", props.getStorage().getEndpoint());
        assertEquals("athena_minio", props.getStorage().getAccessKey());
        assertTrue(
                props.getStorage().getSecretKey() != null
                        && !props.getStorage().getSecretKey().isBlank());
        assertEquals("athena-storage-dev", props.getStorage().getBucket());
        assertFalse(props.getStorage().isSecure());
        assertEquals("http://127.0.0.1:11435/v1", props.getEmbedding().getBaseUrl());
        assertEquals("bge-m3", props.getEmbedding().getModel());
        assertEquals(1024, props.getEmbedding().getDimensions());
        assertEquals("http://127.0.0.1:11436/v1", props.getRerank().getBaseUrl());
        assertEquals("qllama/bge-reranker-v2-m3", props.getRerank().getModel());
        assertEquals("http://127.0.0.1:8095", props.getOcr().getBaseUrl());
        assertTrue(
                props.getOcr().getApiKey() != null && !props.getOcr().getApiKey().isBlank());
        assertEquals(120.0, props.getOcr().getTimeoutSeconds());
        assertEquals(4, props.getWorkers().getRun().getWorkerConcurrency());
        assertEquals(0.35, props.getWorkers().getKnowledge().getSemanticMinScore());
        assertTrue(props.getGuardrails().isEnabled());
        assertEquals(128, props.getHttpClient().getMaxRequests());
        assertEquals(64, props.getHttpClient().getMaxRequestsPerHost());
        assertEquals(64, props.getHttpClient().getMaxIdleConnections());
        assertEquals(5L, props.getHttpClient().getKeepAliveDurationMinutes());
        assertEquals(15L, props.getHttpClient().getConnectTimeoutSeconds());
        assertEquals(30L, props.getHttpClient().getWriteTimeoutSeconds());
        assertEquals(60L, props.getHttpClient().getReadTimeoutSeconds());
        assertTrue(props.getHttpClient().isRetryOnConnectionFailure());
        assertEquals(IdentitySpoofingPolicy.OVERRIDE, props.getSecurity().getIdentitySpoofingPolicy());
        assertEquals(
                "employee_no",
                props.getSecurity().getIdentityBoundParams().get("operator_no"));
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
                                Map.entry("ATHENA_REDIS_URL", "redis://redis.internal:6379/1"),
                                Map.entry("ATHENA_STORAGE_ENDPOINT", "minio.internal:9000"),
                                Map.entry("ATHENA_STORAGE_ACCESS_KEY", "ak"),
                                Map.entry("ATHENA_STORAGE_SECRET_KEY", "sk"),
                                Map.entry("ATHENA_STORAGE_BUCKET", "athena-private"),
                                Map.entry("ATHENA_STORAGE_SECURE", "false"),
                                Map.entry("ATHENA_RUN_WORKER_CONCURRENCY", "8"),
                                Map.entry("ATHENA_RUN_LEASE_SECONDS", "45"),
                                Map.entry("ATHENA_RUN_HEARTBEAT_SECONDS", "10"),
                                Map.entry("ATHENA_RUN_EXECUTION_SECONDS", "600"),
                                Map.entry("ATHENA_RUN_CANCEL_POLL_SECONDS", "0.5"),
                                Map.entry("ATHENA_RUN_QUEUE_POLL_SECONDS", "1.5"),
                                Map.entry("ATHENA_RUN_RECLAIM_SECONDS", "6.0"),
                                Map.entry("ATHENA_RUN_TOOL_TIMEOUT_SECONDS", "60.0"),
                                Map.entry("ATHENA_RUN_TOOL_CONCURRENCY", "6"),
                                Map.entry("ATHENA_RUN_SHUTDOWN_DRAIN_SECONDS", "45.0"),
                                Map.entry("ATHENA_MCP_STDIO_BASE_ENV_NAMES", "PATH,HOME"),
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
                                Map.entry("ATHENA_RERANK_TIMEOUT_SECONDS", "12.5"),
                                Map.entry("ATHENA_RERANK_MAX_RETRIES", "2"),
                                Map.entry("ATHENA_HTTP_CLIENT_MAX_REQUESTS", "256"),
                                Map.entry("ATHENA_HTTP_CLIENT_MAX_REQUESTS_PER_HOST", "96"),
                                Map.entry("ATHENA_HTTP_CLIENT_CONNECT_TIMEOUT_SECONDS", "20"),
                                Map.entry("ATHENA_HTTP_CLIENT_RETRY_ON_CONNECTION_FAILURE", "false"),
                                Map.entry("ATHENA_LOG_LEVEL", "DEBUG")));

        assertEquals(
                "jdbc:postgresql://db.internal:5432/athena?sslmode=require",
                env.getProperty("spring.datasource.url"));
        assertEquals("athena_user", env.getProperty("spring.datasource.username"));
        assertEquals("p@ssword", env.getProperty("spring.datasource.password"));
        assertEquals("16", env.getProperty("spring.datasource.hikari.maximum-pool-size"));
        assertEquals("redis://redis.internal:6379/1", env.getProperty("spring.data.redis.url"));

        AthenaProperties props = Binder.get(env).bind("athena", AthenaProperties.class).get();

        assertEquals("redis://redis.internal:6379/1", props.getRedis().getUrl());
        assertEquals("minio.internal:9000", props.getStorage().getEndpoint());
        assertEquals("athena-private", props.getStorage().getBucket());
        assertFalse(props.getStorage().isSecure());
        assertEquals(8, props.getWorkers().getRun().getWorkerConcurrency());
        assertEquals(45, props.getWorkers().getRun().getLeaseSeconds());
        assertEquals(60.0, props.getWorkers().getRun().getToolTimeoutSeconds());
        assertEquals(6, props.getWorkers().getRun().getToolConcurrency());
        assertEquals(45.0, props.getWorkers().getRun().getShutdownDrainSeconds());
        assertEquals("PATH,HOME", props.getMcp().getStdioBaseEnvNames());
        assertEquals("/usr/bin/python3", props.getSkill().getPythonExecutable());
        assertEquals("/tmp/athena-skills", props.getSkill().getTempRoot());
        assertEquals(SandboxMode.REMOTE, props.getSandbox().getMode());
        assertEquals("http://sandbox-gateway:8090", props.getSandbox().getEndpoint());
        assertEquals("sbx-token", props.getSandbox().getAuthToken());
        assertTrue(props.getSandbox().isToolEnabled());
        assertFalse(props.getSandbox().isToolRequiresApproval());
        assertEquals(90, props.getSandbox().getTimeoutSeconds());
        assertEquals(240, props.getSandbox().getMaxTimeoutSeconds());
        assertEquals(67108864L, props.getSandbox().getMaxArtifactsTotalBytes());
        assertEquals(20971520L, props.getSandbox().getMaxArtifactBytes());
        assertEquals(12, props.getSandbox().getMaxArtifacts());
        assertEquals("https://rerank.internal/v1", props.getRerank().getBaseUrl());
        assertEquals("sk-rerank", props.getRerank().getApiKey());
        assertEquals("BAAI/bge-reranker-v2-m3", props.getRerank().getModel());
        assertEquals(40, props.getRerank().getCandidateLimit());
        assertEquals(0.25, props.getRerank().getMinScore());
        assertEquals(12.5, props.getRerank().getTimeoutSeconds());
        assertEquals(2, props.getRerank().getMaxRetries());
        assertEquals(256, props.getHttpClient().getMaxRequests());
        assertEquals(96, props.getHttpClient().getMaxRequestsPerHost());
        assertEquals(20L, props.getHttpClient().getConnectTimeoutSeconds());
        assertFalse(props.getHttpClient().isRetryOnConnectionFailure());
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

        AthenaProperties props = Binder.get(env).bind("athena", AthenaProperties.class).get();

        assertEquals("redis://host.docker.internal:6379/0", props.getRedis().getUrl());
        assertEquals("http://host.docker.internal:8090", props.getSandbox().getEndpoint());
        assertEquals("host.docker.internal:9000", props.getStorage().getEndpoint());
        assertEquals("http://host.docker.internal:11435/v1", props.getEmbedding().getBaseUrl());
        assertEquals("http://host.docker.internal:11436/v1", props.getRerank().getBaseUrl());
        assertEquals("http://host.docker.internal:8095", props.getOcr().getBaseUrl());
    }

    private static StandardEnvironment loadEnvironmentWithApplicationYml(
            Map<String, Object> envOverrides) throws IOException {
        StandardEnvironment env = new StandardEnvironment();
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
