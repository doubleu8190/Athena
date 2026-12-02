package com.athena.config;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.boot.SpringApplication;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;

class AthenaEnvironmentPostProcessorTest {

    @Test
    void parsePostgresqlUrls() {
        AthenaEnvironmentPostProcessor.JdbcUrlComponents parsed =
                AthenaEnvironmentPostProcessor.parseDatabaseUrl(
                        "postgresql://athena_user:p%40ssword@db.internal:5432/athena?sslmode=require");
        assertEquals("jdbc:postgresql://db.internal:5432/athena?sslmode=require", parsed.jdbcUrl());
        assertEquals("athena_user", parsed.username());
        assertEquals("p@ssword", parsed.password());

        AthenaEnvironmentPostProcessor.JdbcUrlComponents plain =
                AthenaEnvironmentPostProcessor.parseDatabaseUrl("postgresql://localhost/athena");
        assertEquals("jdbc:postgresql://localhost/athena", plain.jdbcUrl());
        assertNull(plain.username());
        assertNull(plain.password());

        assertThrows(
                IllegalArgumentException.class,
                () ->
                        AthenaEnvironmentPostProcessor.parseDatabaseUrl(
                                "postgresql+asyncpg://localhost/athena"));
    }

    @Test
    void mapStorageAndRunEnvironmentVariables() {
        StandardEnvironment env = new StandardEnvironment();
        env.getPropertySources()
                .addFirst(
                        new MapPropertySource(
                                "testEnv",
                                Map.ofEntries(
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
                                        Map.entry("ATHENA_MCP_STDIO_BASE_ENV_NAMES", "PATH,HOME"),
                                        Map.entry("ATHENA_SKILL_PYTHON_EXECUTABLE", "/usr/bin/python3"),
                                        Map.entry("ATHENA_SKILL_TEMP_ROOT", "/tmp/athena-skills"),
                                        Map.entry("ATHENA_RERANK_BASE_URL", "https://rerank.internal/v1"),
                                        Map.entry("ATHENA_RERANK_API_KEY", "sk-rerank"),
                                        Map.entry("ATHENA_RERANK_MODEL", "BAAI/bge-reranker-v2-m3"),
                                        Map.entry("ATHENA_RERANK_CANDIDATE_LIMIT", "40"),
                                        Map.entry("ATHENA_RERANK_MIN_SCORE", "0.25"),
                                        Map.entry("ATHENA_RERANK_TIMEOUT_SECONDS", "12.5"),
                                        Map.entry("ATHENA_RERANK_MAX_RETRIES", "2"))));

        new AthenaEnvironmentPostProcessor().postProcessEnvironment(env, new SpringApplication());

        assertEquals("minio.internal:9000", env.getProperty("athena.storage.endpoint"));
        assertEquals("athena-private", env.getProperty("athena.storage.bucket"));
        assertEquals("false", env.getProperty("athena.storage.secure"));
        assertEquals("8", env.getProperty("athena.workers.run.worker-concurrency"));
        assertEquals("45", env.getProperty("athena.workers.run.lease-seconds"));
        assertEquals("60.0", env.getProperty("athena.workers.run.tool-timeout-seconds"));
        assertEquals("6", env.getProperty("athena.workers.run.tool-concurrency"));
        assertEquals("PATH,HOME", env.getProperty("athena.mcp.stdio-base-env-names"));
        assertEquals("/usr/bin/python3", env.getProperty("athena.skill.python-executable"));
        assertEquals("/tmp/athena-skills", env.getProperty("athena.skill.temp-root"));
        assertEquals("https://rerank.internal/v1", env.getProperty("athena.rerank.base-url"));
        assertEquals("sk-rerank", env.getProperty("athena.rerank.api-key"));
        assertEquals("BAAI/bge-reranker-v2-m3", env.getProperty("athena.rerank.model"));
        assertEquals("40", env.getProperty("athena.rerank.candidate-limit"));
        assertEquals("0.25", env.getProperty("athena.rerank.min-score"));
        assertEquals("12.5", env.getProperty("athena.rerank.timeout-seconds"));
        assertEquals("2", env.getProperty("athena.rerank.max-retries"));
    }
}
