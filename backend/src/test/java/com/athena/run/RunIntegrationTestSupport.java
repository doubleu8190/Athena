package com.athena.run;

import static org.junit.jupiter.api.Assertions.fail;

import com.athena.access.mapper.ResourceVisibilityGrantMapper;
import com.athena.access.service.AccessPolicyService;
import com.athena.auth.mapper.AuthSessionMapper;
import com.athena.auth.service.SuperAdminSessionVerifier;
import com.athena.config.AthenaProperties;
import com.athena.config.TestProperties;
import com.athena.config.properties.EmbeddingProperties;
import com.athena.config.properties.FeishuProperties;
import com.athena.config.properties.QdrantProperties;
import com.athena.config.JacksonConfig;
import com.athena.config.RedisStreamConfig.RedisPubSubRegistrar;
import com.athena.run.service.RunStreamNotificationHub;
import com.athena.config.properties.LlmProperties;
import com.athena.config.properties.McpProperties;
import com.athena.config.properties.RunStreamProperties;
import com.athena.config.properties.RunWorkerProperties;
import com.athena.config.properties.SecurityProperties;
import com.athena.config.properties.SkillProperties;
import com.athena.config.properties.StorageProperties;
import com.athena.config.properties.ToolProperties;
import com.athena.file.mapper.SessionFileMapper;
import com.athena.common.SearchTextTokenizer;
import com.athena.common.TextEmbeddingPort;
import com.athena.knowledge.pipeline.ChineseTokenizer;
import com.athena.llm.LlmGatewayTestFactory;
import com.athena.llm.client.LlmClient;
import com.athena.llm.client.TokenCounter;
import com.athena.llm.enums.TokenizerEncoding;
import com.athena.llm.mapper.LlmCompressionPolicyVersionMapper;
import com.athena.llm.mapper.LlmCurrentCompressionPolicyMapper;
import com.athena.llm.mapper.LlmDefaultModelProfileMapper;
import com.athena.llm.mapper.LlmModelProfileVersionMapper;
import com.athena.llm.mapper.LlmProviderMapper;
import com.athena.llm.model.LlmModels.LlmProviderCreateRequest;
import com.athena.llm.model.LlmModels.LlmProviderResponse;
import com.athena.llm.model.LlmModels.ModelProfileCreateRequest;
import com.athena.llm.model.LlmModels.ModelProfileResponse;
import com.athena.llm.provider.LlmProviderDriverRegistry;
import com.athena.llm.provider.StandardOpenAiDriver;
import com.athena.llm.service.LlmProviderService;
import com.athena.llm.service.ModelProfileService;
import com.athena.memory.client.MemoryQdrantClient;
import com.athena.memory.service.MemoryIndexService;
import com.athena.memory.service.MemoryService;
import com.athena.org.client.FeishuClient;
import com.athena.org.service.OrgService;
import com.athena.preference.service.PreferenceService;
import com.athena.run.mapper.SessionContextEpisodeMapper;
import com.athena.run.mapper.SessionContextLedgerMapper;
import com.athena.run.worker.RunContextAssembler;
import com.athena.security.model.AuthSessionPort;
import com.athena.mcp.mapper.McpToolMapper;
import com.athena.message.mapper.ConversationMessageMapper;
import com.athena.message.mapper.ExecutionMessageMapper;
import com.athena.message.service.ExecutionMessageWriter;
import com.athena.org.mapper.DepartmentMapper;
import com.athena.org.mapper.DeptAdminScopeMapper;
import com.athena.org.mapper.UserDepartmentMapper;
import com.athena.org.mapper.UserMapper;
import com.athena.preference.mapper.UserMemoryMapper;
import com.athena.preference.mapper.UserWorkProfileMapper;
import com.athena.project.mapper.ProjectMapper;
import com.athena.run.enums.RunStatus;
import com.athena.run.mapper.RunEventMapper;
import com.athena.run.mapper.RunInputRequestMapper;
import com.athena.run.mapper.RunMapper;
import com.athena.run.mapper.RunReasoningMapper;
import com.athena.run.mapper.RunRequestMapper;
import com.athena.run.mapper.RunSnapshotMapper;
import com.athena.run.mapper.RunToolCallMapper;
import com.athena.run.service.AutoTitleService;
import com.athena.run.service.RunContextSnapshotStore;
import com.athena.run.service.RunEventPublisher;
import com.athena.run.service.RunReasoningService;
import com.athena.run.service.RunService;
import com.athena.run.service.RunSnapshotService;
import com.athena.run.service.RunStreamEpochRegistry;
import com.athena.run.service.RunStreamProtocol;
import com.athena.run.service.RunStreamService;
import com.athena.run.service.SessionHistoryRecallService;
import com.athena.run.service.SubagentProjectionService;
import com.athena.run.service.ToolCallProjectionHelper;
import com.athena.run.worker.SubagentRunCoordinator;
import com.athena.security.enums.AuthProvider;
import com.athena.security.enums.UserRole;
import com.athena.security.enums.UserStatus;
import com.athena.security.model.AuthContext;
import com.athena.security.model.AuthUser;
import com.athena.session.mapper.SessionMapper;
import com.athena.skill.mapper.SkillExecutionMapper;
import com.athena.skill.mapper.SkillMapper;
import com.athena.skill.mapper.SkillVersionMapper;
import com.athena.skill.runtime.MarkdownSkillParser;
import com.athena.skill.runtime.SkillPackageService;
import com.athena.skill.service.SkillService;
import com.athena.storage.ObjectStorageService;
import com.athena.subagent.mapper.SubagentMapper;
import com.athena.systemprompt.mapper.SystemPromptSettingMapper;
import com.athena.systemprompt.mapper.SystemPromptVersionMapper;
import com.athena.tool.runtime.McpIdentityArgumentBinder;
import com.athena.tool.service.ToolApprovalFormatter;
import com.baomidou.mybatisplus.annotation.DbType;
import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.config.GlobalConfig;
import com.baomidou.mybatisplus.core.handlers.MybatisEnumTypeHandler;
import com.baomidou.mybatisplus.extension.plugins.MybatisPlusInterceptor;
import com.baomidou.mybatisplus.extension.plugins.inner.PaginationInnerInterceptor;
import com.baomidou.mybatisplus.extension.spring.MybatisSqlSessionFactoryBean;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.List;
import java.util.Objects;
import java.util.Properties;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;
import javax.sql.DataSource;
import okhttp3.OkHttpClient;
import org.apache.ibatis.executor.Executor;
import org.apache.ibatis.mapping.MappedStatement;
import org.apache.ibatis.plugin.Interceptor;
import org.apache.ibatis.plugin.Intercepts;
import org.apache.ibatis.plugin.Invocation;
import org.apache.ibatis.plugin.Plugin;
import org.apache.ibatis.plugin.Signature;
import org.apache.ibatis.session.ResultHandler;
import org.apache.ibatis.session.RowBounds;
import org.apache.ibatis.session.SqlSessionFactory;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Assumptions;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.beans.factory.config.YamlPropertiesFactoryBean;
import org.springframework.lang.Nullable;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceClientConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.EnableTransactionManagement;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * run 模块真实 PostgreSQL 隔离 Schema + 可选真实 Redis + 本地 JDK HttpServer 集成测试支撑类（0 Mock / 0 Proxy / 0 MockWebServer）。
 */
public final class RunIntegrationTestSupport {

    public static final Instant DEFAULT_NOW = Instant.parse("2026-12-12T00:00:00Z");

    private static final String REQUIRE_POSTGRES_PROPERTY = "athena.it.require-postgres";
    private static final String REQUIRE_POSTGRES_ENV = "ATHENA_IT_REQUIRE_POSTGRES";
    private static final String REQUIRE_REDIS_PROPERTY = "athena.it.require-redis";
    private static final String REQUIRE_REDIS_ENV = "ATHENA_IT_REQUIRE_REDIS";
    private static final String TEST_MASTER_KEY_B64 =
            Base64.getEncoder()
                    .encodeToString(
                            "0123456789abcdef0123456789abcdef".getBytes(StandardCharsets.UTF_8));

    private static final ObjectMapper JSON = JacksonConfig.sharedJsonMapper();

    private RunIntegrationTestSupport() {}

    public static final class LocalStreamingOpenAiServer implements AutoCloseable {

        public record ToolCallSpec(String id, String name, String argumentsJson) {}

        public record ResponseSpec(
                int statusCode,
                String rawErrorBody,
                List<String> reasoningChunks,
                List<String> textChunks,
                List<ToolCallSpec> toolCalls,
                String finishReason,
                Integer promptTokens,
                Integer completionTokens,
                Integer totalTokens,
                long chunkDelayMs) {

            public static ResponseSpec text(String content) {
                return new ResponseSpec(
                        200,
                        null,
                        List.of(),
                        content != null && !content.isEmpty() ? List.of(content) : List.of(),
                        List.of(),
                        "stop",
                        12,
                        8,
                        20,
                        0L);
            }

            public static ResponseSpec textChunks(
                    List<String> chunks, int promptTokens, int compTokens) {
                return new ResponseSpec(
                        200,
                        null,
                        List.of(),
                        chunks != null ? chunks : List.of(),
                        List.of(),
                        "stop",
                        promptTokens,
                        compTokens,
                        promptTokens + compTokens,
                        0L);
            }

            public static ResponseSpec textChunks(
                    List<String> chunks, int promptTokens, int compTokens, long chunkDelayMs) {
                return new ResponseSpec(
                        200,
                        null,
                        List.of(),
                        chunks != null ? chunks : List.of(),
                        List.of(),
                        "stop",
                        promptTokens,
                        compTokens,
                        promptTokens + compTokens,
                        chunkDelayMs);
            }

            public static ResponseSpec reasoningAndText(
                    List<String> reasoningChunks,
                    List<String> textChunks,
                    int promptTokens,
                    int compTokens) {
                return new ResponseSpec(
                        200,
                        null,
                        reasoningChunks != null ? reasoningChunks : List.of(),
                        textChunks != null ? textChunks : List.of(),
                        List.of(),
                        "stop",
                        promptTokens,
                        compTokens,
                        promptTokens + compTokens,
                        0L);
            }

            public static ResponseSpec toolCalls(
                    List<String> reasoningChunks,
                    List<String> textChunks,
                    List<ToolCallSpec> toolCalls,
                    int promptTokens,
                    int compTokens) {
                return new ResponseSpec(
                        200,
                        null,
                        reasoningChunks != null ? reasoningChunks : List.of(),
                        textChunks != null ? textChunks : List.of(),
                        toolCalls != null ? toolCalls : List.of(),
                        "tool_calls",
                        promptTokens,
                        compTokens,
                        promptTokens + compTokens,
                        0L);
            }

            public static ResponseSpec error(int statusCode, String rawBody) {
                return new ResponseSpec(
                        statusCode,
                        rawBody != null ? rawBody : "{\"error\":{\"message\":\"upstream_error\"}}",
                        List.of(),
                        List.of(),
                        List.of(),
                        null,
                        null,
                        null,
                        null,
                        0L);
            }
        }

        private final HttpServer server;
        private final AtomicInteger requestCount = new AtomicInteger(0);
        private final List<String> requestBodies = new CopyOnWriteArrayList<>();
        private final ConcurrentLinkedQueue<ResponseSpec> queue = new ConcurrentLinkedQueue<>();
        private final AtomicReference<ResponseSpec> defaultResponse =
                new AtomicReference<>(ResponseSpec.text("OK"));

        public LocalStreamingOpenAiServer() throws IOException {
            this.server = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
            this.server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
            this.server.createContext("/", this::handle);
            this.server.start();
        }

        public String baseUrl() {
            return "http://localhost:" + server.getAddress().getPort() + "/v1";
        }

        public int requestCount() {
            return requestCount.get();
        }

        public List<String> requestBodies() {
            return List.copyOf(requestBodies);
        }

        public String lastRequestBody() {
            return requestBodies.isEmpty() ? null : requestBodies.get(requestBodies.size() - 1);
        }

        public void setDefaultResponse(ResponseSpec spec) {
            defaultResponse.set(spec);
        }

        public void enqueue(ResponseSpec spec) {
            queue.add(spec);
        }

        public void enqueueText(String content) {
            queue.add(ResponseSpec.text(content));
        }

        public void enqueueEpisodeJson(String episodeJson) {
            queue.add(ResponseSpec.text(episodeJson));
        }

        public void enqueueEpisodeJson(String episodeJson, int promptTokens, int completionTokens) {
            queue.add(new ResponseSpec(
                    200, null, List.of(), List.of(episodeJson), List.of(),
                    "stop", promptTokens, completionTokens, promptTokens + completionTokens, 0L));
        }

        public void enqueueForgedToolCallIdEpisode(String forgedToolCallId, String span) {
            String ref = "tool_call_id:" + forgedToolCallId;
            enqueueEpisodeJson(
                    "{\"summary\":\"伪造工具引用\",\"facts\":[{\"fact\":\"伪造引用事实\",\"subject\":null,\"scope_hint\":null,\"evidence_ref\":\""
                            + ref + "\",\"verbatim_spans\":[\"" + span + "\"]}],\"ledger_patches\":[],\"evidence_refs\":[\""
                            + ref + "\"]}");
        }

        public void enqueueTamperedNumberEpisode(String evidenceRef, String tamperedSpan) {
            enqueueEpisodeJson(
                    "{\"summary\":\"篡改数值\",\"facts\":[{\"fact\":\"篡改后的数值\",\"subject\":null,\"scope_hint\":null,\"evidence_ref\":\""
                            + evidenceRef + "\",\"verbatim_spans\":[\"" + tamperedSpan
                            + "\"]}],\"ledger_patches\":[],\"evidence_refs\":[\"" + evidenceRef + "\"]}");
        }

        public void enqueueCrossRowContaminationEpisode(
                String evidenceRef, String subject, String spanA, String spanB) {
            enqueueEpisodeJson(
                    "{\"summary\":\"跨行串值\",\"facts\":[{\"fact\":\"" + subject + " " + spanB
                            + "\",\"subject\":\"" + subject + "\",\"scope_hint\":null,\"evidence_ref\":\""
                            + evidenceRef + "\",\"verbatim_spans\":[\"" + spanA + "\",\"" + spanB
                            + "\"]}],\"ledger_patches\":[],\"evidence_refs\":[\"" + evidenceRef + "\"]}");
        }

        public void enqueueDelayedNonStreamingResponse(long delayMs, String content) {
            queue.add(new ResponseSpec(
                    200, null, List.of(), content != null ? List.of(content) : List.of(),
                    List.of(), "stop", 12, 8, 20, delayMs));
        }

        public void enqueueTimeout(long delayMs) {
            enqueueDelayedNonStreamingResponse(delayMs, "{}");
        }

        public JsonNode lastRequestJson() {
            String body = lastRequestBody();
            if (body == null) {
                return null;
            }
            try {
                return JSON.readTree(body);
            } catch (Exception e) {
                throw new IllegalStateException("Invalid JSON request body", e);
            }
        }

        public void assertLastRequestStrictJsonSchema() {
            JsonNode req = lastRequestJson();
            if (req == null) {
                fail("Expected at least one captured request");
            }
            JsonNode rf = req.path("response_format");
            if (!"json_schema".equals(rf.path("type").asText())) {
                fail("Expected response_format.type == json_schema, actual: " + rf);
            }
            if (!rf.path("json_schema").path("strict").asBoolean(false)) {
                fail("Expected response_format.json_schema.strict == true, actual: " + rf);
            }
        }

        public void enqueueError(int statusCode, String rawBody) {
            queue.add(ResponseSpec.error(statusCode, rawBody));
        }

        private void handle(HttpExchange exchange) throws IOException {
            requestCount.incrementAndGet();
            String body =
                    new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            requestBodies.add(body);
            boolean streaming = false;
            try {
                JsonNode root = JSON.readTree(body);
                streaming = root.path("stream").asBoolean(false);
            } catch (Exception ignored) {
            }
            ResponseSpec spec = queue.poll();
            if (spec == null) {
                spec = defaultResponse.get();
            }
            if (spec.statusCode() != 200) {
                writeJson(exchange, spec.statusCode(), spec.rawErrorBody());
                return;
            }
            if (streaming) {
                writeSseStream(exchange, spec);
            } else {
                writeNonStreamingJson(exchange, spec);
            }
        }

        private void writeNonStreamingJson(HttpExchange exchange, ResponseSpec spec)
                throws IOException {
            try {
                sleepIfNeeded(spec.chunkDelayMs());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
            Map<String, Object> msg = new LinkedHashMap<>();
            msg.put("role", "assistant");
            msg.put("content", String.join("", spec.textChunks()));
            if (!spec.reasoningChunks().isEmpty()) {
                msg.put("reasoning_content", String.join("", spec.reasoningChunks()));
            }
            if (!spec.toolCalls().isEmpty()) {
                List<Map<String, Object>> tcs = new ArrayList<>();
                for (ToolCallSpec tc : spec.toolCalls()) {
                    Map<String, Object> fn = new LinkedHashMap<>();
                    fn.put("name", tc.name());
                    fn.put("arguments", tc.argumentsJson());
                    Map<String, Object> item = new LinkedHashMap<>();
                    item.put("id", tc.id());
                    item.put("type", "function");
                    item.put("function", fn);
                    tcs.add(item);
                }
                msg.put("tool_calls", tcs);
            }
            Map<String, Object> choice = new LinkedHashMap<>();
            choice.put("index", 0);
            choice.put("message", msg);
            choice.put("finish_reason", spec.finishReason() != null ? spec.finishReason() : "stop");
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("id", "chatcmpl-run-test");
            payload.put("object", "chat.completion");
            payload.put("created", 1700000000L);
            payload.put("model", "gpt-4o-mini");
            payload.put("choices", List.of(choice));
            if (spec.promptTokens() != null || spec.completionTokens() != null || spec.totalTokens() != null) {
                payload.put("usage", usageMap(spec));
            }
            writeJson(exchange, 200, JSON.writeValueAsString(payload));
        }

        private void writeSseStream(HttpExchange exchange, ResponseSpec spec) throws IOException {
            exchange.getResponseHeaders().set("Content-Type", "text/event-stream; charset=utf-8");
            exchange.getResponseHeaders().set("Cache-Control", "no-cache");
            exchange.sendResponseHeaders(200, 0);
            try (OutputStream os = exchange.getResponseBody()) {
                for (String rc : spec.reasoningChunks()) {
                    sleepIfNeeded(spec.chunkDelayMs());
                    writeSseChunk(os, Map.of("reasoning_content", rc), null);
                }
                for (String tc : spec.textChunks()) {
                    sleepIfNeeded(spec.chunkDelayMs());
                    writeSseChunk(os, Map.of("content", tc), null);
                }
                for (int i = 0; i < spec.toolCalls().size(); i++) {
                    sleepIfNeeded(spec.chunkDelayMs());
                    ToolCallSpec tc = spec.toolCalls().get(i);
                    Map<String, Object> fn = new LinkedHashMap<>();
                    fn.put("name", tc.name());
                    fn.put("arguments", tc.argumentsJson());
                    Map<String, Object> item = new LinkedHashMap<>();
                    item.put("index", i);
                    item.put("id", tc.id());
                    item.put("type", "function");
                    item.put("function", fn);
                    writeSseChunk(os, Map.of("tool_calls", List.of(item)), null);
                }
                writeSseChunk(os, Map.of(), spec.finishReason() != null ? spec.finishReason() : "stop");
                if (spec.promptTokens() != null || spec.completionTokens() != null || spec.totalTokens() != null) {
                    Map<String, Object> usageChunk = new LinkedHashMap<>();
                    usageChunk.put("id", "chatcmpl-run-test");
                    usageChunk.put("object", "chat.completion.chunk");
                    usageChunk.put("choices", List.of());
                    usageChunk.put("usage", usageMap(spec));
                    writeSseData(os, JSON.writeValueAsString(usageChunk));
                }
                writeSseData(os, "[DONE]");
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }

        private static void writeSseChunk(OutputStream os, Map<String, Object> delta, String finishReason) throws IOException {
            Map<String, Object> choice = new LinkedHashMap<>();
            choice.put("index", 0);
            choice.put("delta", delta);
            choice.put("finish_reason", finishReason);
            Map<String, Object> chunk = new LinkedHashMap<>();
            chunk.put("id", "chatcmpl-run-test");
            chunk.put("object", "chat.completion.chunk");
            chunk.put("choices", List.of(choice));
            writeSseData(os, JSON.writeValueAsString(chunk));
        }

        private static void writeSseData(OutputStream os, String data) throws IOException {
            os.write(("data: " + data + "\n\n").getBytes(StandardCharsets.UTF_8));
            os.flush();
        }

        private static Map<String, Object> usageMap(ResponseSpec spec) {
            Map<String, Object> usage = new LinkedHashMap<>();
            usage.put("prompt_tokens", spec.promptTokens() != null ? spec.promptTokens() : 0);
            usage.put("completion_tokens", spec.completionTokens() != null ? spec.completionTokens() : 0);
            usage.put("total_tokens", spec.totalTokens() != null ? spec.totalTokens() : 0);
            return usage;
        }

        private static void sleepIfNeeded(long delayMs) throws InterruptedException {
            if (delayMs > 0L) {
                Thread.sleep(delayMs);
            }
        }

        private static void writeJson(HttpExchange exchange, int status, String json) throws IOException {
            byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(status, bytes.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(bytes);
            }
        }

        @Override
        public void close() {
            server.stop(0);
        }
    }

    public static final class RunPropsHolder {
        public AthenaProperties root = new AthenaProperties();
        public TestProperties.McpBuilder mcp = TestProperties.mcp();
        public TestProperties.LlmBuilder llm = TestProperties.llm();
        public TestProperties.SecurityBuilder security = TestProperties.security();
        public TestProperties.SkillBuilder skill = TestProperties.skill();
        public TestProperties.ToolBuilder tool = TestProperties.tool();
        public TestProperties.RunStreamBuilder runStream = TestProperties.runStream();
        public TestProperties.RunWorkerBuilder runWorker = TestProperties.runWorker();
    }

    public record RunContext(
            DataSource dataSource,
            JdbcTemplate jdbc,
            Clock clock,
            TransactionTemplate transactionTemplate,
            AthenaProperties properties,
            ObjectMapper objectMapper,
            OkHttpClient okHttpClient,
            LocalStreamingOpenAiServer openAiServer,
            StringRedisTemplate redis,
            RunStreamNotificationHub notificationHub,
            Set<String> trackedRedisKeys,
            AnnotationConfigApplicationContext appCtx,
            LlmClient openAiClient,
            ModelProfileService modelProfileService,
            LlmProviderService providerService,
            ExecutionMessageWriter executionMessageWriter,
            AccessPolicyService accessPolicyService,
            SkillService skillService,
            RunEventPublisher eventPublisher,
            RunStreamEpochRegistry epochRegistry,
            RunContextSnapshotStore contextSnapshotStore,
            RunSnapshotService snapshotService,
            RunReasoningService reasoningService,
            AutoTitleService autoTitleService,
            ToolCallProjectionHelper toolCallProjectionHelper,
            SubagentProjectionService subagentProjectionService,
            SessionHistoryRecallService historyRecallService,
            SubagentRunCoordinator subagentRunCoordinator,
            RunService runService,
            RunStreamService runStreamService,
            RunContextAssembler contextAssembler,
            TokenCounter tokenCounter,
            PreferenceService preferenceService,
            MemoryService memoryService,
            SessionContextLedgerMapper sessionContextLedgerMapper,
            SessionContextEpisodeMapper sessionContextEpisodeMapper,
            RunMapper runMapper,
            RunRequestMapper runRequestMapper,
            RunEventMapper runEventMapper,
            RunInputRequestMapper runInputRequestMapper,
            RunToolCallMapper runToolCallMapper,
            RunSnapshotMapper runSnapshotMapper,
            RunReasoningMapper runReasoningMapper,
            SessionMapper sessionMapper,
            SessionFileMapper sessionFileMapper,
            ConversationMessageMapper conversationMessageMapper,
            ExecutionMessageMapper executionMessageMapper,
            SubagentMapper subagentMapper,
            McpToolMapper mcpToolMapper,
            UserMapper userMapper,
            ProjectMapper projectMapper,
            SystemPromptSettingMapper systemPromptSettingMapper,
            SystemPromptVersionMapper systemPromptVersionMapper,
            StatusQueryCounter statusQueryCounter) {

        public long statusQueryCount() {
            return statusQueryCounter.count();
        }

        public void resetStatusQueryCount() {
            statusQueryCounter.reset();
        }

        public long queryCount(String statementId) {
            return statusQueryCounter.count(statementId);
        }

        public void resetQueryCounts() {
            statusQueryCounter.resetAll();
        }

        public void trackRunRedisKeys(String runId) {
            trackedRedisKeys.add(RunStreamProtocol.metaKey(runId));
            trackedRedisKeys.add(RunStreamProtocol.streamKey(runId));
            trackedRedisKeys.add(RunContextSnapshotStore.snapshotKey(runId));
        }
    }

    @Intercepts(
            @Signature(
                    type = Executor.class,
                    method = "query",
                    args = {
                        MappedStatement.class,
                        Object.class,
                        RowBounds.class,
                        ResultHandler.class
                    }))
    public static final class StatusQueryCounter implements Interceptor {

        private static final String SELECT_STATUS_BY_ID =
                "com.athena.run.mapper.RunMapper.selectStatusById";

        private final AtomicLong count = new AtomicLong();
        private final Map<String, AtomicLong> statementCounts = new ConcurrentHashMap<>();

        @Override
        public Object intercept(Invocation invocation) throws Throwable {
            Object[] args = invocation.getArgs();
            if (args.length > 0 && args[0] instanceof MappedStatement statement) {
                String statementId = statement.getId();
                statementCounts.computeIfAbsent(statementId, ignored -> new AtomicLong()).incrementAndGet();
                if (SELECT_STATUS_BY_ID.equals(statementId)) {
                    count.incrementAndGet();
                }
            }
            return invocation.proceed();
        }

        @Override
        public Object plugin(Object target) {
            return Plugin.wrap(target, this);
        }

        @Override
        public void setProperties(Properties properties) {
        }

        void reset() {
            count.set(0L);
        }

        void resetAll() {
            count.set(0L);
            statementCounts.clear();
        }

        long count() {
            return count.get();
        }

        long count(String statementId) {
            AtomicLong statementCount = statementCounts.get(statementId);
            return statementCount != null ? statementCount.get() : 0L;
        }
    }

    @FunctionalInterface
    public interface RunAction {
        void run(RunContext ctx) throws Exception;
    }

    @Configuration
    @EnableTransactionManagement(proxyTargetClass = true)
    static class RunSpringConfig {

        @Bean
        PlatformTransactionManager transactionManager(DataSource dataSource) {
            return new DataSourceTransactionManager(dataSource);
        }

        @Bean
        TransactionTemplate transactionTemplate(PlatformTransactionManager txManager) {
            return new TransactionTemplate(txManager);
        }

        @Bean
        ObjectMapper objectMapper() {
            return JacksonConfig.sharedJsonMapper();
        }

        @Bean
        AccessPolicyService accessPolicyService(
                UserMapper userMapper,
                DepartmentMapper departmentMapper,
                UserDepartmentMapper userDepartmentMapper,
                DeptAdminScopeMapper deptAdminScopeMapper,
                ResourceVisibilityGrantMapper grantMapper,
                Clock clock) {
            return new AccessPolicyService(
                    userMapper,
                    departmentMapper,
                    userDepartmentMapper,
                    deptAdminScopeMapper,
                    grantMapper,
                    clock);
        }

        @Bean
        LlmProviderDriverRegistry llmProviderDriverRegistry(
                OkHttpClient okHttpClient, ObjectMapper objectMapper) {
            return LlmGatewayTestFactory.createDriverRegistry(okHttpClient, objectMapper);
        }

        @Bean
        LlmProviderService llmProviderService(
                LlmProviderMapper providerMapper,
                LlmModelProfileVersionMapper profileMapper,
                LlmProviderDriverRegistry driverRegistry,
                AuthSessionMapper authSessionMapper,
                UserMapper userMapper,
                McpProperties mcpProperties,
                PlatformTransactionManager transactionManager,
                Clock clock) {
            return new LlmProviderService(
                    providerMapper,
                    profileMapper,
                    driverRegistry,
                    new SuperAdminSessionVerifier(authSessionMapper, userMapper, clock),
                    mcpProperties,
                    transactionManager,
                    clock);
        }

        @Bean
        ModelProfileService modelProfileService(
                LlmModelProfileVersionMapper profileMapper,
                LlmProviderMapper providerMapper,
                LlmProviderDriverRegistry driverRegistry,
                LlmDefaultModelProfileMapper defaultMapper,
                LlmCompressionPolicyVersionMapper policyVersionMapper,
                LlmCurrentCompressionPolicyMapper currentPolicyMapper,
                AuthSessionMapper authSessionMapper,
                UserMapper userMapper,
                McpProperties mcpProperties,
                LlmProperties llmProperties,
                Clock clock) {
            return new ModelProfileService(
                    profileMapper,
                    providerMapper,
                    driverRegistry,
                    defaultMapper,
                    policyVersionMapper,
                    currentPolicyMapper,
                    new SuperAdminSessionVerifier(authSessionMapper, userMapper, clock),
                    mcpProperties,
                    llmProperties,
                    clock);
        }

        @Bean
        LlmClient llmClient(OkHttpClient okHttpClient, LlmProperties llmProperties) {
            return LlmGatewayTestFactory.createGateway(okHttpClient, llmProperties);
        }

        @Bean
        ExecutionMessageWriter executionMessageWriter(
                ExecutionMessageMapper executionMessageMapper,
                TransactionTemplate transactionTemplate) {
            return new ExecutionMessageWriter(executionMessageMapper, transactionTemplate);
        }

        @Bean
        RunEventPublisher runEventPublisher(
                RunMapper runMapper,
                RunEventMapper runEventMapper,
                @Nullable StringRedisTemplate redisTemplate,
                Clock clock,
                RunStreamProperties streamProperties) {
            return new RunEventPublisher(
                    runMapper, runEventMapper, redisTemplate, clock, streamProperties);
        }

        @Bean
        RunStreamEpochRegistry runStreamEpochRegistry(
                RunMapper runMapper,
                @Nullable StringRedisTemplate redisTemplate,
                Clock clock,
                RunStreamProperties streamProperties) {
            return new RunStreamEpochRegistry(runMapper, redisTemplate, clock, streamProperties);
        }

        @Bean
        RunContextSnapshotStore runContextSnapshotStore(
                @Nullable StringRedisTemplate redisTemplate,
                Clock clock,
                @Nullable RunWorkerProperties workerProperties) {
            return new RunContextSnapshotStore(redisTemplate, clock, workerProperties);
        }

        @Bean
        RunSnapshotService runSnapshotService(RunSnapshotMapper runSnapshotMapper) {
            return new RunSnapshotService(runSnapshotMapper);
        }

        @Bean
        RunReasoningService runReasoningService(
                RunMapper runMapper,
                RunReasoningMapper runReasoningMapper,
                SessionMapper sessionMapper,
                RunEventPublisher eventPublisher,
                Clock clock) {
            return new RunReasoningService(
                    runMapper, runReasoningMapper, sessionMapper, eventPublisher, clock);
        }

        @Bean
        AutoTitleService autoTitleService(
                SessionMapper sessionMapper,
                ModelProfileService modelProfileService,
                LlmClient llmClient) {
            return new AutoTitleService(sessionMapper, modelProfileService, llmClient);
        }

        @Bean
        McpIdentityArgumentBinder mcpIdentityArgumentBinder(
                UserMapper userMapper, SecurityProperties securityProperties) {
            return new McpIdentityArgumentBinder(userMapper, securityProperties);
        }

        @Bean
        ToolApprovalFormatter toolApprovalFormatter() {
            return new ToolApprovalFormatter();
        }

        @Bean
        ToolCallProjectionHelper toolCallProjectionHelper(
                ExecutionMessageMapper executionMessageMapper,
                McpToolMapper mcpToolMapper,
                ToolApprovalFormatter toolApprovalFormatter,
                ObjectMapper objectMapper,
                McpIdentityArgumentBinder identityArgumentBinder) {
            return new ToolCallProjectionHelper(
                    executionMessageMapper,
                    mcpToolMapper,
                    toolApprovalFormatter,
                    objectMapper,
                    identityArgumentBinder);
        }

        @Bean
        SubagentProjectionService subagentProjectionService(
                RunMapper runMapper,
                RunToolCallMapper runToolCallMapper,
                RunInputRequestMapper runInputRequestMapper,
                ConversationMessageMapper conversationMessageMapper,
                ToolCallProjectionHelper toolCallProjectionHelper,
                RunSnapshotService runSnapshotService,
                RunReasoningMapper runReasoningMapper,
                ExecutionMessageMapper executionMessageMapper) {
            return new SubagentProjectionService(
                    runMapper,
                    runToolCallMapper,
                    runInputRequestMapper,
                    conversationMessageMapper,
                    toolCallProjectionHelper,
                    runSnapshotService,
                    runReasoningMapper,
                    executionMessageMapper);
        }

        @Bean
        SessionHistoryRecallService sessionHistoryRecallService(
                SessionMapper sessionMapper,
                RunMapper runMapper,
                ConversationMessageMapper conversationMessageMapper,
                ExecutionMessageMapper executionMessageMapper,
                RunToolCallMapper runToolCallMapper,
                @Nullable SessionContextEpisodeMapper episodeMapper,
                ToolProperties toolProperties) {
            return new SessionHistoryRecallService(
                    sessionMapper,
                    runMapper,
                    conversationMessageMapper,
                    executionMessageMapper,
                    runToolCallMapper,
                    episodeMapper,
                    toolProperties);
        }

        @Bean
        SubagentRunCoordinator subagentRunCoordinator(
                RunMapper runMapper,
                RunToolCallMapper runToolCallMapper,
                RunInputRequestMapper runInputRequestMapper,
                ExecutionMessageMapper executionMessageMapper,
                ExecutionMessageWriter executionMessageWriter,
                SubagentMapper subagentMapper,
                AccessPolicyService accessPolicyService,
                ModelProfileService modelProfileService,
                RunEventPublisher eventPublisher,
                Clock clock,
                TransactionTemplate transactionTemplate,
                RunSnapshotService runSnapshotService,
                @Nullable RunContextSnapshotStore snapshotStore,
                @Nullable RunWorkerProperties workerProps) {
            return new SubagentRunCoordinator(
                    runMapper,
                    runToolCallMapper,
                    runInputRequestMapper,
                    executionMessageMapper,
                    executionMessageWriter,
                    subagentMapper,
                    accessPolicyService,
                    modelProfileService,
                    eventPublisher,
                    clock,
                    transactionTemplate,
                    runSnapshotService,
                    snapshotStore,
                    workerProps);
        }

        @Bean
        MarkdownSkillParser markdownSkillParser() {
            return new MarkdownSkillParser();
        }

        @Bean
        SkillPackageService skillPackageService(
                ObjectStorageService objectStorageService, SkillProperties skillProperties) {
            return new SkillPackageService(objectStorageService, skillProperties);
        }

        @Bean
        SkillService skillService(
                SkillMapper skillMapper,
                SkillVersionMapper versionMapper,
                SkillExecutionMapper executionMapper,
                MarkdownSkillParser markdownParser,
                SkillPackageService packageService,
                AccessPolicyService accessPolicyService,
                ObjectStorageService objectStorageService,
                TransactionTemplate transactionTemplate) {
            return new SkillService(
                    skillMapper,
                    versionMapper,
                    executionMapper,
                    markdownParser,
                    packageService,
                    accessPolicyService,
                    objectStorageService,
                    transactionTemplate);
        }

        @Bean
        RunService runService(
                SessionMapper sessionMapper,
                RunMapper runMapper,
                RunRequestMapper runRequestMapper,
                RunEventMapper runEventMapper,
                RunInputRequestMapper runInputRequestMapper,
                RunToolCallMapper runToolCallMapper,
                ConversationMessageMapper conversationMessageMapper,
                ExecutionMessageWriter executionMessageWriter,
                SystemPromptSettingMapper systemPromptSettingMapper,
                ModelProfileService modelProfileService,
                RunEventPublisher eventPublisher,
                Clock clock,
                ToolCallProjectionHelper toolCallProjectionHelper,
                SubagentProjectionService subagentProjectionService,
                SubagentRunCoordinator subagentRunCoordinator,
                SkillService skillService,
                ProjectMapper projectMapper,
                RunSnapshotService runSnapshotService) {
            return new RunService(
                    sessionMapper,
                    runMapper,
                    runRequestMapper,
                    runEventMapper,
                    runInputRequestMapper,
                    runToolCallMapper,
                    conversationMessageMapper,
                    executionMessageWriter,
                    systemPromptSettingMapper,
                    modelProfileService,
                    eventPublisher,
                    clock,
                    toolCallProjectionHelper,
                    subagentProjectionService,
                    subagentRunCoordinator,
                    skillService,
                    projectMapper,
                    runSnapshotService,
                    (com.athena.run.service.RunContextSnapshotStore) null);
        }

        @Bean
        TokenCounter tokenCounter() {
            return new TokenCounter();
        }

        @Bean
        PreferenceService preferenceService(
                UserWorkProfileMapper profileMapper,
                UserMemoryMapper memoryMapper,
                UserMapper userMapper,
                Clock clock) {
            return new PreferenceService(profileMapper, userMapper, clock);
        }

        @Bean
        MemoryQdrantClient memoryQdrantClient(OkHttpClient okHttpClient) {
            return new MemoryQdrantClient(QdrantProperties.defaults(), EmbeddingProperties.defaults(), okHttpClient);
        }

        @Bean
        SearchTextTokenizer searchTextTokenizer() {
            return new ChineseTokenizer();
        }

        @Bean
        MemoryIndexService memoryIndexService(
                MemoryQdrantClient qdrantClient, SearchTextTokenizer tokenizer) {
            TextEmbeddingPort unconfigured =
                    new TextEmbeddingPort() {
                        @Override
                        public boolean isConfigured() {
                            return false;
                        }

                        @Override
                        public List<float[]> embed(List<String> texts) {
                            return List.of();
                        }
                    };
            return new MemoryIndexService(qdrantClient, unconfigured, tokenizer);
        }

        @Bean
        MemoryService memoryService(
                UserMemoryMapper memoryMapper,
                UserWorkProfileMapper profileMapper,
                UserMapper userMapper,
                ProjectMapper projectMapper,
                MemoryIndexService memoryIndexService,
                Clock clock) {
            return new MemoryService(
                    memoryMapper,
                    profileMapper,
                    userMapper,
                    projectMapper,
                    memoryIndexService,
                    clock);
        }

        @Bean
        OrgService orgService(
                UserMapper userMapper,
                DepartmentMapper departmentMapper,
                UserDepartmentMapper userDepartmentMapper,
                DeptAdminScopeMapper deptAdminScopeMapper,
                TransactionTemplate transactionTemplate,
                AthenaProperties properties,
                Clock clock) {
            AuthSessionPort authPort =
                    new AuthSessionPort() {
                        @Override
                        public boolean isSessionActive(
                                String userId, String sessionId, Instant now) {
                            return true;
                        }

                        @Override
                        public int revokeAllByUserId(String userId, Instant now) {
                            return 0;
                        }
                    };
            return new OrgService(
                    userMapper,
                    departmentMapper,
                    userDepartmentMapper,
                    deptAdminScopeMapper,
                    authPort,
                    new FeishuClient(FeishuProperties.defaults(), clock),
                    transactionTemplate,
                    clock);
        }

        @Bean
        RunContextAssembler runContextAssembler(
                ProjectMapper projectMapper,
                ConversationMessageMapper conversationMessageMapper,
                ExecutionMessageMapper executionMessageMapper,
                RunToolCallMapper runToolCallMapper,
                SessionContextLedgerMapper ledgerMapper,
                SessionContextEpisodeMapper episodeMapper,
                SystemPromptVersionMapper systemPromptVersionMapper,
                PreferenceService preferenceService,
                ModelProfileService modelProfileService,
                TokenCounter tokenCounter,
                LlmClient llmClient,
                Clock clock,
                UserMapper userMapper,
                OrgService orgService,
                MemoryService memoryService,
                @Nullable RunContextSnapshotStore snapshotStore,
                @Nullable LlmProperties llmProperties,
                @Nullable TransactionTemplate transactionTemplate) {
            return new RunContextAssembler(
                    projectMapper,
                    conversationMessageMapper,
                    executionMessageMapper,
                    runToolCallMapper,
                    ledgerMapper,
                    episodeMapper,
                    systemPromptVersionMapper,
                    preferenceService,
                    modelProfileService,
                    tokenCounter,
                    llmClient,
                    clock,
                    userMapper,
                    orgService,
                    memoryService,
                    snapshotStore,
                    llmProperties,
                    transactionTemplate);
        }

        @Bean
        RunStreamService runStreamService(
                RunMapper runMapper,
                RunEventMapper runEventMapper,
                RunReasoningMapper runReasoningMapper,
                ConversationMessageMapper conversationMessageMapper,
                @Nullable StringRedisTemplate redisTemplate,
                @Nullable RunStreamNotificationHub notificationHub,
                RunEventPublisher eventPublisher,
                ObjectMapper objectMapper,
                Clock clock,
                SubagentProjectionService subagentProjectionService,
                RunStreamProperties streamProperties,
                RunSnapshotService runSnapshotService) {
            return new RunStreamService(
                    runMapper,
                    runEventMapper,
                    runReasoningMapper,
                    conversationMessageMapper,
                    redisTemplate,
                    notificationHub,
                    eventPublisher,
                    objectMapper,
                    clock,
                    subagentProjectionService,
                    streamProperties,
                    runSnapshotService);
        }
    }

    public static void withIsolatedPg(String prefix, RunAction action) throws Exception {
        withIsolatedEnvironment(
                prefix, false, Clock.fixed(DEFAULT_NOW, ZoneOffset.UTC), null, action);
    }

    public static void withIsolatedPg(String prefix, Clock clock, RunAction action)
            throws Exception {
        withIsolatedEnvironment(prefix, false, clock, null, action);
    }

    public static void withIsolatedPg(
            String prefix, Clock clock, Consumer<RunPropsHolder> customizer, RunAction action)
            throws Exception {
        withIsolatedEnvironment(prefix, false, clock, customizer, action);
    }

    public static void withIsolatedPgAndRedis(String prefix, RunAction action) throws Exception {
        withIsolatedEnvironment(
                prefix, true, Clock.fixed(DEFAULT_NOW, ZoneOffset.UTC), null, action);
    }

    public static void withIsolatedPgAndRedis(
            String prefix, Clock clock, Consumer<RunPropsHolder> customizer, RunAction action)
            throws Exception {
        withIsolatedEnvironment(prefix, true, clock, customizer, action);
    }

    private static void withIsolatedEnvironment(
            String prefix,
            boolean enableRedis,
            Clock clock,
            Consumer<RunPropsHolder> customizer,
            RunAction action)
            throws Exception {
        EnvConnectionInfo envInfo = loadEnvConnectionInfo();
        if (!ensurePostgresReachable(envInfo.dbUrl(), envInfo.dbUser(), envInfo.dbPassword())) {
            return;
        }
        LettuceConnectionFactory redisFactory = null;
        StringRedisTemplate redisTemplate = null;
        RunStreamNotificationHub notificationHub = null;
        RedisPubSubRegistrar pubSubRegistrar = null;
        if (enableRedis) {
            redisFactory = connectRedisOrSkip(envInfo.redisUrl());
            if (redisFactory == null) {
                return;
            }
            redisTemplate = new StringRedisTemplate(redisFactory);
            notificationHub = new RunStreamNotificationHub();
        }

        DriverManagerDataSource adminDs =
                new DriverManagerDataSource(envInfo.dbUrl(), envInfo.dbUser(), envInfo.dbPassword());
        JdbcTemplate adminJdbc = new JdbcTemplate(adminDs);
        String schema = prefix + "_" + UUID.randomUUID().toString().replace("-", "");
        adminJdbc.execute("CREATE SCHEMA " + schema);

        OkHttpClient okHttpClient = new OkHttpClient();
        ObjectStorageService objectStorageService = new ObjectStorageService(StorageProperties.defaults());
        Set<String> trackedRedisKeys = ConcurrentHashMap.newKeySet();

        try (LocalStreamingOpenAiServer openAiServer = new LocalStreamingOpenAiServer()) {
            String sep = envInfo.dbUrl().contains("?") ? "&" : "?";
            DriverManagerDataSource ds =
                    new DriverManagerDataSource(
                            envInfo.dbUrl() + sep + "currentSchema=" + schema + ",public",
                            envInfo.dbUser(),
                            envInfo.dbPassword());
            JdbcTemplate jdbc = new JdbcTemplate(ds);
            Flyway.configure()
                    .dataSource(ds)
                    .schemas(schema)
                    .defaultSchema(schema)
                    .locations("classpath:db/migration")
                    .load()
                    .migrate();

            StatusQueryCounter statusQueryCounter = new StatusQueryCounter();
            SqlSessionTemplate sqlSession = createSqlSession(ds, statusQueryCounter);
            RunPropsHolder holder = new RunPropsHolder();
            holder.mcp.secretKey(TEST_MASTER_KEY_B64).secretKeyVersion(1);
            if (customizer != null) {
                customizer.accept(holder);
            }
            AthenaProperties properties = holder.root;
            McpProperties mcpProperties = holder.mcp.build();
            LlmProperties llmProperties = holder.llm.build();
            SecurityProperties securityProperties = holder.security.build();
            SkillProperties skillProperties = holder.skill.build();
            ToolProperties toolProperties = holder.tool.build();
            RunStreamProperties runStreamProperties = holder.runStream.build();
            RunWorkerProperties runWorkerProperties = holder.runWorker.build();

            try (AnnotationConfigApplicationContext appCtx =
                    new AnnotationConfigApplicationContext()) {
                appCtx.registerBean(DataSource.class, () -> ds);
                appCtx.registerBean(Clock.class, () -> clock);
                appCtx.registerBean(AthenaProperties.class, () -> properties);
                appCtx.registerBean(LlmProperties.class, () -> llmProperties);
                appCtx.registerBean(McpProperties.class, () -> mcpProperties);
                appCtx.registerBean(SecurityProperties.class, () -> securityProperties);
                appCtx.registerBean(SkillProperties.class, () -> skillProperties);
                appCtx.registerBean(ToolProperties.class, () -> toolProperties);
                appCtx.registerBean(RunStreamProperties.class, () -> runStreamProperties);
                appCtx.registerBean(RunWorkerProperties.class, () -> runWorkerProperties);
                appCtx.registerBean(OkHttpClient.class, () -> okHttpClient);
                appCtx.registerBean(ObjectStorageService.class, () -> objectStorageService);
                if (redisTemplate != null) {
                    StringRedisTemplate rt = redisTemplate;
                    RunStreamNotificationHub hub = notificationHub;
                    pubSubRegistrar = new RedisPubSubRegistrar(redisFactory, hub, null);
                    RedisPubSubRegistrar reg = pubSubRegistrar;
                    appCtx.registerBean(StringRedisTemplate.class, () -> rt);
                    appCtx.registerBean(RunStreamNotificationHub.class, () -> hub);
                    appCtx.registerBean(RedisPubSubRegistrar.class, () -> reg);
                }
                registerMappers(appCtx, sqlSession);
                appCtx.register(RunSpringConfig.class);
                appCtx.refresh();

                RunContext ctx =
                        new RunContext(
                                ds,
                                jdbc,
                                clock,
                                appCtx.getBean(TransactionTemplate.class),
                                properties,
                                appCtx.getBean(ObjectMapper.class),
                                okHttpClient,
                                openAiServer,
                                redisTemplate,
                                notificationHub,
                                trackedRedisKeys,
                                appCtx,
                                appCtx.getBean(LlmClient.class),
                                appCtx.getBean(ModelProfileService.class),
                                appCtx.getBean(LlmProviderService.class),
                                appCtx.getBean(ExecutionMessageWriter.class),
                                appCtx.getBean(AccessPolicyService.class),
                                appCtx.getBean(SkillService.class),
                                appCtx.getBean(RunEventPublisher.class),
                                appCtx.getBean(RunStreamEpochRegistry.class),
                                appCtx.getBean(RunContextSnapshotStore.class),
                                appCtx.getBean(RunSnapshotService.class),
                                appCtx.getBean(RunReasoningService.class),
                                appCtx.getBean(AutoTitleService.class),
                                appCtx.getBean(ToolCallProjectionHelper.class),
                                appCtx.getBean(SubagentProjectionService.class),
                                appCtx.getBean(SessionHistoryRecallService.class),
                                appCtx.getBean(SubagentRunCoordinator.class),
                                appCtx.getBean(RunService.class),
                                appCtx.getBean(RunStreamService.class),
                                appCtx.getBean(RunContextAssembler.class),
                                appCtx.getBean(TokenCounter.class),
                                appCtx.getBean(PreferenceService.class),
                                appCtx.getBean(MemoryService.class),
                                appCtx.getBean(SessionContextLedgerMapper.class),
                                appCtx.getBean(SessionContextEpisodeMapper.class),
                                appCtx.getBean(RunMapper.class),
                                appCtx.getBean(RunRequestMapper.class),
                                appCtx.getBean(RunEventMapper.class),
                                appCtx.getBean(RunInputRequestMapper.class),
                                appCtx.getBean(RunToolCallMapper.class),
                                appCtx.getBean(RunSnapshotMapper.class),
                                appCtx.getBean(RunReasoningMapper.class),
                                appCtx.getBean(SessionMapper.class),
                                appCtx.getBean(SessionFileMapper.class),
                                appCtx.getBean(ConversationMessageMapper.class),
                                appCtx.getBean(ExecutionMessageMapper.class),
                                appCtx.getBean(SubagentMapper.class),
                                appCtx.getBean(McpToolMapper.class),
                                appCtx.getBean(UserMapper.class),
                                appCtx.getBean(ProjectMapper.class),
                                appCtx.getBean(SystemPromptSettingMapper.class),
                                appCtx.getBean(SystemPromptVersionMapper.class),
                                statusQueryCounter);
                action.run(ctx);
            }
        } finally {
            if (redisTemplate != null && !trackedRedisKeys.isEmpty()) {
                try {
                    redisTemplate.delete(trackedRedisKeys);
                } catch (Exception ignored) {
                }
            }
            if (pubSubRegistrar != null) {
                try {
                    pubSubRegistrar.destroy();
                } catch (Exception ignored) {
                }
            }
            if (redisFactory != null) {
                try {
                    redisFactory.destroy();
                } catch (Exception ignored) {
                }
            }
            okHttpClient.dispatcher().executorService().shutdown();
            okHttpClient.connectionPool().evictAll();
            adminJdbc.execute("DROP SCHEMA IF EXISTS " + schema + " CASCADE");
        }
    }

    public static AuthContext seedUser(
            JdbcTemplate jdbc, String userId, UserRole role, Instant now) {
        Timestamp ts = Timestamp.from(now);
        Timestamp expires = Timestamp.from(now.plus(Duration.ofDays(1)));
        String authSessionId = "ases_" + userId;
        jdbc.update(
                "INSERT INTO users (id, email, password_hash, display_name, status, role,"
                        + " auth_provider, created_at, updated_at)"
                        + " VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?) ON CONFLICT (id) DO NOTHING",
                userId,
                userId + "@athena.test",
                "argon2id_test_placeholder",
                "User " + userId,
                UserStatus.ACTIVE.value(),
                role.value(),
                AuthProvider.LOCAL.value(),
                ts,
                ts);
        jdbc.update(
                "INSERT INTO auth_sessions (id, user_id, token_sha256, expires_at, created_at)"
                        + " VALUES (?, ?, ?, ?, ?) ON CONFLICT (id) DO NOTHING",
                authSessionId,
                userId,
                "hash_" + authSessionId,
                expires,
                ts);
        return new AuthContext(
                new AuthUser(
                        userId,
                        userId + "@athena.test",
                        "User " + userId,
                        UserStatus.ACTIVE,
                        role,
                        AuthProvider.LOCAL,
                        null,
                        null,
                        now,
                        now),
                authSessionId);
    }

    public static void seedSession(
            JdbcTemplate jdbc, String sessionId, String ownerId, String title, Instant now) {
        Timestamp ts = Timestamp.from(now);
        jdbc.update(
                "INSERT INTO sessions (id, owner_id, title, created_at, updated_at)"
                        + " VALUES (?, ?, ?, ?, ?) ON CONFLICT (id) DO NOTHING",
                sessionId,
                ownerId,
                title,
                ts,
                ts);
    }

    public static ModelProfileResponse seedDefaultModelProfile(
            RunContext ctx, AuthContext admin, String name) {
        LlmProviderResponse provider =
                ctx.providerService()
                        .createProvider(
                                admin,
                                new LlmProviderCreateRequest(
                                        "Run Provider " + name,
                                        StandardOpenAiDriver.DRIVER_KEY,
                                        "sk-run-test-key",
                                        "https://run-test.athena.test/v1",
                                        null,
                                        false))
                        .provider();
        ModelProfileCreateRequest req =
                new ModelProfileCreateRequest(
                        provider.id(),
                        name,
                        "chat_completions",
                        "gpt-4o-mini",
                        128_000,
                        TokenizerEncoding.O200K_BASE,
                        true,
                        true,
                        true,
                        4096,
                        60,
                        180,
                        4,
                        null,
                        0.0,
                        true,
                        "General",
                        "Run integration test model",
                        false);
        ModelProfileResponse created = ctx.modelProfileService().create(admin, req);
        ctx.jdbc()
                .update(
                        "UPDATE llm_providers SET base_url = ? WHERE id = ?",
                        ctx.openAiServer().baseUrl(),
                        provider.id());
        ctx.jdbc()
                .update(
                        "UPDATE llm_model_profile_versions SET base_url = ? WHERE id = ?",
                        ctx.openAiServer().baseUrl(),
                        created.id());
        ctx.modelProfileService().setDefault(admin, created.id());
        return created;
    }

    public static void seedRun(
            TransactionTemplate tx,
            JdbcTemplate jdbc,
            String runId,
            String sessionId,
            String ownerId,
            RunStatus status,
            Instant now) {
        seedRun(tx, jdbc, runId, sessionId, ownerId, status, 0, null, null, 1L, null, now);
    }

    public static void seedRun(
            TransactionTemplate tx,
            JdbcTemplate jdbc,
            String runId,
            String sessionId,
            String ownerId,
            RunStatus status,
            int depth,
            String parentRunId,
            String workerId,
            long executionEpoch,
            Instant leaseExpiresAt,
            Instant now) {
        Timestamp ts = Timestamp.from(now);
        String msgId = "cmsg_" + runId;
        tx.executeWithoutResult(
                s -> {
                    List<String> existingProfiles =
                            jdbc.queryForList(
                                    "SELECT id FROM llm_model_profile_versions ORDER BY created_at"
                                            + " DESC LIMIT 1",
                                    String.class);
                    String modelProfileId;
                    if (!existingProfiles.isEmpty()) {
                        modelProfileId = existingProfiles.get(0);
                    } else {
                        modelProfileId = "llmprof_seed";
                        jdbc.update(
                                "INSERT INTO llm_providers (id, name, driver_key, base_url,"
                                        + " api_key_ciphertext, api_key_nonce,"
                                        + " api_key_encryption_key_version, enabled, created_at,"
                                        + " updated_at) VALUES ('llmprov_seed', 'Seed Provider',"
                                        + " 'openai', 'http://localhost/v1', ?, ?, 1, true, ?, ?)"
                                        + " ON CONFLICT (id) DO NOTHING",
                                new byte[] {1, 2, 3, 4},
                                new byte[] {1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12},
                                ts,
                                ts);
                        jdbc.update(
                                "INSERT INTO llm_model_profile_versions (id, provider_id, name,"
                                        + " protocol, base_url, model, context_window_tokens,"
                                        + " tokenizer_encoding, max_output_tokens,"
                                        + " request_timeout_seconds, execution_timeout_seconds,"
                                        + " max_concurrency, created_at, updated_at) VALUES (?"
                                        + ", 'llmprov_seed', 'Seed Model', 'chat_completions',"
                                        + " 'http://localhost/v1', 'gpt-4o-mini', 128000,"
                                        + " 'o200k_base', 4096, 60, 180, 4, ?, ?) ON CONFLICT (id)"
                                        + " DO NOTHING",
                                modelProfileId,
                                ts,
                                ts);
                    }
                    Long maxSeq =
                            jdbc.queryForObject(
                                    "SELECT COALESCE(MAX(sequence), 0) FROM conversation_messages"
                                            + " WHERE session_id = ?",
                                    Long.class,
                                    sessionId);
                    long nextSeq = (maxSeq != null ? maxSeq : 0L) + 1L;
                    jdbc.update(
                            "INSERT INTO conversation_messages (id, session_id, run_id, sequence,"
                                    + " role, status, context_turn_id, parts, created_at, metadata)"
                                    + " VALUES (?, ?, ?, ?, 'user', 'completed', ?,"
                                    + " '[{\"type\":\"text\",\"text\":\"seed\"}]'::jsonb, ?,"
                                    + " '{}'::jsonb)",
                            msgId,
                            sessionId,
                            runId,
                            nextSeq,
                            "turn_" + runId,
                            ts);
                    jdbc.update(
                            "INSERT INTO runs (id, session_id, owner_id, status, root_run_id,"
                                    + " parent_run_id, depth, trigger_message_id,"
                                    + " context_cutoff_sequence, model_profile_id,"
                                    + " main_prompt_version_id,"
                                    + " worker_id, execution_epoch, lease_expires_at, queued_at,"
                                    + " created_at, updated_at)"
                                    + " VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?,"
                                    + " ?)",
                            runId,
                            sessionId,
                            ownerId,
                            status.value(),
                            parentRunId != null ? parentRunId : runId,
                            parentRunId,
                            depth,
                            msgId,
                            nextSeq,
                            modelProfileId,
                            "sysprompt_main_initial",
                            workerId,
                            executionEpoch,
                            leaseExpiresAt != null ? Timestamp.from(leaseExpiresAt) : null,
                            ts,
                            ts,
                            ts);
                });
    }

    public static String toPartsJson(List<com.athena.message.model.MessagePart> parts)
            throws com.fasterxml.jackson.core.JsonProcessingException {
        return JacksonConfig.createJsonbMapper()
                .writerFor(
                        new com.fasterxml.jackson.core.type.TypeReference<
                                List<com.athena.message.model.MessagePart>>() {})
                .writeValueAsString(parts);
    }

    public static void seedConversationMessage(
            JdbcTemplate jdbc,
            String id,
            String sessionId,
            String role,
            long sequence,
            String partsJson,
            String runId,
            Instant now) {
        jdbc.update(
                "INSERT INTO conversation_messages (id, session_id, run_id, sequence,"
                        + " role, status, context_turn_id, parts, created_at, metadata)"
                        + " VALUES (?, ?, ?, ?, ?, 'completed', ?, ?::jsonb, ?, '{}'::jsonb)",
                id,
                sessionId,
                runId,
                sequence,
                role,
                runId != null ? "turn_" + runId : null,
                partsJson,
                Timestamp.from(now));
    }

    public static void seedExecutionMessage(
            JdbcTemplate jdbc,
            String id,
            String sessionId,
            String runId,
            long sequence,
            String role,
            String partsJson,
            Instant now) {
        seedExecutionMessage(jdbc, id, sessionId, runId, sequence, role, null, partsJson, now);
    }

    public static void seedExecutionMessage(
            JdbcTemplate jdbc,
            String id,
            String sessionId,
            String runId,
            long sequence,
            String role,
            String protocolToolCallId,
            String partsJson,
            Instant now) {
        jdbc.update(
                "INSERT INTO execution_messages (id, session_id, run_id, thread_id, sequence,"
                        + " role, protocol_tool_call_id, parts, created_at, metadata)"
                        + " VALUES (?, ?, ?, ?, ?, ?, ?, ?::jsonb, ?, '{}'::jsonb)",
                id,
                sessionId,
                runId,
                runId,
                sequence,
                role,
                protocolToolCallId,
                partsJson,
                Timestamp.from(now));
    }

    public static void seedToolCall(
            JdbcTemplate jdbc,
            String id,
            String runId,
            String sessionId,
            String protocolToolCallId,
            long ordinal,
            long roundNo,
            String toolId,
            String toolKind,
            String functionName,
            String status,
            String callMessageId,
            String resultMessageId,
            String errorCode,
            String outcomeJson,
            Instant now) {
        String effectiveCallMsgId = callMessageId;
        if (effectiveCallMsgId == null) {
            effectiveCallMsgId = "emsg_auto_" + id;
            Long maxSeq =
                    jdbc.queryForObject(
                            "SELECT COALESCE(MAX(sequence), 0) FROM execution_messages WHERE"
                                    + " session_id = ?",
                            Long.class,
                            sessionId);
            long nextSeq = (maxSeq != null ? maxSeq : 0L) + 1L;
            seedExecutionMessage(
                    jdbc, effectiveCallMsgId, sessionId, runId, nextSeq, "assistant", null, "[]", now);
        }
        Timestamp ts = Timestamp.from(now);
        jdbc.update(
                "INSERT INTO run_tool_calls (id, run_id, session_id, protocol_tool_call_id,"
                        + " ordinal, tool_id, tool_kind, function_name, execution_epoch, status,"
                        + " call_message_id, result_message_id, requires_approval,"
                        + " approval_requested_at, error_code, outcome, round_no)"
                        + " VALUES (?, ?, ?, ?, ?, ?, ?, ?, 1, ?, ?, ?, ?, ?, ?, ?::jsonb, ?)",
                id,
                runId,
                sessionId,
                protocolToolCallId,
                ordinal,
                toolId,
                toolKind,
                functionName,
                status,
                effectiveCallMsgId,
                resultMessageId,
                "pending_approval".equals(status),
                ts,
                errorCode,
                outcomeJson,
                roundNo);
    }

    private static void registerMappers(
            AnnotationConfigApplicationContext appCtx, SqlSessionTemplate sqlSession) {
        for (Class<?> mapperClass : allMapperClasses()) {
            registerMapperBean(appCtx, sqlSession, mapperClass);
        }
    }

    private static <T> void registerMapperBean(
            AnnotationConfigApplicationContext appCtx,
            SqlSessionTemplate sqlSession,
            Class<T> mapperClass) {
        appCtx.registerBean(mapperClass, () -> sqlSession.getMapper(mapperClass));
    }

    private static List<Class<?>> allMapperClasses() {
        return List.of(
                UserMapper.class,
                AuthSessionMapper.class,
                DepartmentMapper.class,
                UserDepartmentMapper.class,
                DeptAdminScopeMapper.class,
                ResourceVisibilityGrantMapper.class,
                ProjectMapper.class,
                SessionMapper.class,
                SessionFileMapper.class,
                ConversationMessageMapper.class,
                ExecutionMessageMapper.class,
                RunMapper.class,
                RunRequestMapper.class,
                RunEventMapper.class,
                RunInputRequestMapper.class,
                RunToolCallMapper.class,
                RunSnapshotMapper.class,
                RunReasoningMapper.class,
                SessionContextLedgerMapper.class,
                SessionContextEpisodeMapper.class,
                SubagentMapper.class,
                McpToolMapper.class,
                SystemPromptSettingMapper.class,
                SystemPromptVersionMapper.class,
                LlmModelProfileVersionMapper.class,
                LlmProviderMapper.class,
                LlmDefaultModelProfileMapper.class,
                LlmCompressionPolicyVersionMapper.class,
                LlmCurrentCompressionPolicyMapper.class,
                UserMemoryMapper.class,
                UserWorkProfileMapper.class,
                SkillMapper.class,
                SkillVersionMapper.class,
                SkillExecutionMapper.class);
    }

    private static SqlSessionTemplate createSqlSession(
            DataSource ds, StatusQueryCounter statusQueryCounter) throws Exception {
        MybatisConfiguration configuration = new MybatisConfiguration();
        configuration.setMapUnderscoreToCamelCase(true);
        configuration.setDefaultEnumTypeHandler(MybatisEnumTypeHandler.class);
        for (Class<?> mapper : allMapperClasses()) {
            configuration.addMapper(mapper);
        }

        MybatisPlusInterceptor interceptor = new MybatisPlusInterceptor();
        interceptor.addInnerInterceptor(new PaginationInnerInterceptor(DbType.POSTGRE_SQL));

        MybatisSqlSessionFactoryBean factoryBean = new MybatisSqlSessionFactoryBean();
        factoryBean.setDataSource(ds);
        factoryBean.setConfiguration(configuration);
        factoryBean.setPlugins(interceptor, statusQueryCounter);

        GlobalConfig globalConfig = new GlobalConfig();
        GlobalConfig.DbConfig dbConfig = new GlobalConfig.DbConfig();
        dbConfig.setIdType(IdType.INPUT);
        globalConfig.setDbConfig(dbConfig);
        factoryBean.setGlobalConfig(globalConfig);

        SqlSessionFactory factory = Objects.requireNonNull(factoryBean.getObject());
        return new SqlSessionTemplate(factory);
    }

    private record EnvConnectionInfo(
            String dbUrl, String dbUser, String dbPassword, String redisUrl) {}

    private static EnvConnectionInfo loadEnvConnectionInfo() {
        YamlPropertiesFactoryBean yaml = new YamlPropertiesFactoryBean();
        yaml.setResources(new ClassPathResource("application.yml"));
        Properties defaults = Objects.requireNonNull(yaml.getObject());
        StandardEnvironment env = new StandardEnvironment();
        String dbUrl = env.resolvePlaceholders(defaults.getProperty("spring.datasource.url"));
        String dbUser = env.resolvePlaceholders(defaults.getProperty("spring.datasource.username"));
        String dbPass = env.resolvePlaceholders(defaults.getProperty("spring.datasource.password"));
        String redisUrl =
                env.resolvePlaceholders(
                        defaults.getProperty(
                                "spring.data.redis.url", "redis://127.0.0.1:6379/0"));
        return new EnvConnectionInfo(dbUrl, dbUser, dbPass, redisUrl);
    }

    private static boolean ensurePostgresReachable(String url, String user, String pass) {
        Properties props = new Properties();
        props.setProperty("user", user);
        props.setProperty("password", pass);
        props.setProperty("connectTimeout", "2");
        props.setProperty("loginTimeout", "2");
        try (Connection ignored = DriverManager.getConnection(url, props)) {
            return true;
        } catch (SQLException e) {
            if (isRequired(REQUIRE_POSTGRES_PROPERTY, REQUIRE_POSTGRES_ENV)) {
                fail("PostgreSQL is required for integration tests (" + url + "): " + e.getMessage(), e);
            }
            Assumptions.assumeTrue(false, "PostgreSQL unavailable: " + e.getMessage());
            return false;
        }
    }

    private static LettuceConnectionFactory connectRedisOrSkip(String redisUrl) {
        try {
            URI uri = URI.create(redisUrl);
            String host = uri.getHost() != null ? uri.getHost() : "127.0.0.1";
            int port = uri.getPort() > 0 ? uri.getPort() : 6379;
            RedisStandaloneConfiguration cfg = new RedisStandaloneConfiguration(host, port);
            if (uri.getPath() != null && uri.getPath().length() > 1) {
                cfg.setDatabase(Integer.parseInt(uri.getPath().substring(1)));
            }
            LettuceClientConfiguration clientCfg =
                    LettuceClientConfiguration.builder()
                            .commandTimeout(Duration.ofSeconds(2))
                            .build();
            LettuceConnectionFactory factory = new LettuceConnectionFactory(cfg, clientCfg);
            factory.afterPropertiesSet();
            factory.start();
            try (var conn = factory.getConnection()) {
                conn.ping();
            }
            return factory;
        } catch (Exception e) {
            if (isRequired(REQUIRE_REDIS_PROPERTY, REQUIRE_REDIS_ENV)) {
                fail("Redis is required for integration tests (" + redisUrl + "): " + e.getMessage(), e);
            }
            Assumptions.assumeTrue(false, "Redis unavailable: " + e.getMessage());
            return null;
        }
    }

    private static boolean isRequired(String sysProp, String envVar) {
        return Boolean.parseBoolean(System.getProperty(sysProp))
                || "true".equalsIgnoreCase(System.getenv(envVar))
                || "true".equalsIgnoreCase(System.getenv("CI"));
    }
}
