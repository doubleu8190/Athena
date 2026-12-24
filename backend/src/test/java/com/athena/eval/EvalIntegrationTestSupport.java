package com.athena.eval;

import com.athena.config.TestProperties;
import com.athena.config.properties.EmbeddingProperties;

import static org.junit.jupiter.api.Assertions.fail;

import com.athena.access.mapper.ResourceVisibilityGrantMapper;
import com.athena.access.service.AccessPolicyService;
import com.athena.auth.mapper.AuthSessionMapper;
import com.athena.auth.service.SuperAdminSessionVerifier;
import com.athena.common.SearchTextTokenizer;
import com.athena.common.TextEmbeddingPort;
import com.athena.config.AthenaProperties;
import com.athena.config.JacksonConfig;
import com.athena.config.properties.EvalProperties;
import com.athena.config.properties.LlmProperties;
import com.athena.config.properties.McpProperties;
import com.athena.config.properties.QdrantProperties;
import com.athena.config.properties.RunStreamProperties;
import com.athena.config.properties.RunWorkerProperties;
import com.athena.config.properties.SecurityProperties;
import com.athena.config.properties.SkillProperties;
import com.athena.config.properties.StorageProperties;
import com.athena.eval.grader.EvalGraderEngine;
import com.athena.eval.grader.LlmJudgeGrader;
import com.athena.eval.grader.RuleGraderEvaluator;
import com.athena.eval.mapper.EvalCaseDraftMapper;
import com.athena.eval.mapper.EvalDatasetMapper;
import com.athena.eval.mapper.EvalDatasetVersionMapper;
import com.athena.eval.mapper.EvalGraderResultMapper;
import com.athena.eval.mapper.EvalRunMapper;
import com.athena.eval.mapper.EvalTrialMapper;
import com.athena.eval.mapper.EvalVersionCaseMapper;
import com.athena.eval.service.EvalDatasetExchangeService;
import com.athena.eval.service.EvalDatasetService;
import com.athena.eval.service.EvalReportService;
import com.athena.eval.service.EvalRunService;
import com.athena.eval.service.EvalSessionImportService;
import com.athena.file.mapper.SessionFileMapper;
import com.athena.knowledge.pipeline.ChineseTokenizer;
import com.athena.llm.LlmGatewayTestFactory;
import com.athena.llm.client.LlmClient;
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
import com.athena.maintenance.mapper.DatabaseMaintenanceMapper;
import com.athena.maintenance.service.SessionPurgeService;
import com.athena.mcp.mapper.McpToolMapper;
import com.athena.memory.client.MemoryQdrantClient;
import com.athena.memory.service.MemoryIndexService;
import com.athena.memory.service.MemoryService;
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
import com.athena.run.mapper.RunEventMapper;
import com.athena.run.mapper.RunInputRequestMapper;
import com.athena.run.mapper.RunMapper;
import com.athena.run.mapper.RunReasoningMapper;
import com.athena.run.mapper.RunRequestMapper;
import com.athena.run.mapper.RunSnapshotMapper;
import com.athena.run.mapper.RunToolCallMapper;
import com.athena.run.service.RunContextSnapshotStore;
import com.athena.run.service.RunEventPublisher;
import com.athena.run.service.RunService;
import com.athena.run.service.RunSnapshotService;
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
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.minio.BucketExistsArgs;
import io.minio.MakeBucketArgs;
import io.minio.MinioClient;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Properties;
import java.util.UUID;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import javax.sql.DataSource;
import okhttp3.OkHttpClient;
import org.apache.ibatis.session.SqlSessionFactory;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Assumptions;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.beans.factory.config.YamlPropertiesFactoryBean;
import org.springframework.lang.Nullable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.PropertySource;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.EnableTransactionManagement;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * eval 模块真实 PostgreSQL 隔离 Schema + 可选真实 MinIO + 本地 JDK HttpServer（OpenAI Judge
 * / Qdrant 哨兵）
 * 集成测试支撑类（0 Mock / 0 Proxy / 0 MockWebServer）。
 */
public final class EvalIntegrationTestSupport {

    public static final Instant DEFAULT_NOW = Instant.parse("2026-12-12T00:00:00Z");

    private static final ObjectMapper JSON = JacksonConfig.sharedJsonMapper();
    private static final String REQUIRE_POSTGRES_PROPERTY = "athena.it.require-postgres";
    private static final String REQUIRE_POSTGRES_ENV = "ATHENA_IT_REQUIRE_POSTGRES";
    private static final String REQUIRE_MINIO_PROPERTY = "athena.it.require-minio";
    private static final String REQUIRE_MINIO_ENV = "ATHENA_IT_REQUIRE_MINIO";
    private static final String TEST_MASTER_KEY_B64 = Base64.getEncoder()
            .encodeToString(
                    "0123456789abcdef0123456789abcdef".getBytes(StandardCharsets.UTF_8));

    private EvalIntegrationTestSupport() {
    }

    /**
     * 基于 JDK HttpServer 的本地 OpenAI Chat Completions 服务，支持按序排队或固定返回 JSON 与 Usage。
     */
    public static final class LocalOpenAiServer implements AutoCloseable {

        public record ChatResponseSpec(
                int statusCode,
                String content,
                Integer promptTokens,
                Integer completionTokens,
                Integer totalTokens) {
        }

        private final HttpServer server;
        private final AtomicInteger requestCount = new AtomicInteger(0);
        private final AtomicReference<String> lastRequestBody = new AtomicReference<>();
        private final ConcurrentLinkedQueue<ChatResponseSpec> queue = new ConcurrentLinkedQueue<>();
        private final AtomicReference<ChatResponseSpec> defaultResponse = new AtomicReference<>(
                new ChatResponseSpec(
                        200,
                        "{\"score\":1.0,\"passed\":true,\"reasoning\":\"ok\"}",
                        10,
                        5,
                        15));

        public LocalOpenAiServer() throws IOException {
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

        public String lastRequestBody() {
            return lastRequestBody.get();
        }

        public void setDefaultResponse(
                String content, int promptTokens, int completionTokens, int totalTokens) {
            defaultResponse.set(
                    new ChatResponseSpec(
                            200, content, promptTokens, completionTokens, totalTokens));
        }

        public void enqueueJson(
                String content, int promptTokens, int completionTokens, int totalTokens) {
            queue.add(
                    new ChatResponseSpec(
                            200, content, promptTokens, completionTokens, totalTokens));
        }

        public void enqueueError(int statusCode, String rawBody) {
            queue.add(new ChatResponseSpec(statusCode, rawBody, null, null, null));
        }

        private void handle(HttpExchange exchange) throws IOException {
            requestCount.incrementAndGet();
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            lastRequestBody.set(body);
            ChatResponseSpec spec = queue.poll();
            if (spec == null) {
                spec = defaultResponse.get();
            }
            if (spec.statusCode() != 200) {
                writeJson(exchange, spec.statusCode(), spec.content());
                return;
            }
            Map<String, Object> msg = new LinkedHashMap<>();
            msg.put("role", "assistant");
            msg.put("content", spec.content());
            Map<String, Object> choice = new LinkedHashMap<>();
            choice.put("index", 0);
            choice.put("message", msg);
            choice.put("finish_reason", "stop");

            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("id", "chatcmpl-eval-test");
            payload.put("object", "chat.completion");
            payload.put("created", 1700000000L);
            payload.put("model", "judge-model");
            payload.put("choices", List.of(choice));
            if (spec.promptTokens() != null
                    || spec.completionTokens() != null
                    || spec.totalTokens() != null) {
                Map<String, Object> usage = new LinkedHashMap<>();
                usage.put("prompt_tokens", spec.promptTokens() != null ? spec.promptTokens() : 0);
                usage.put(
                        "completion_tokens",
                        spec.completionTokens() != null ? spec.completionTokens() : 0);
                usage.put("total_tokens", spec.totalTokens() != null ? spec.totalTokens() : 0);
                payload.put("usage", usage);
            }
            writeJson(exchange, 200, JSON.writeValueAsString(payload));
        }

        @Override
        public void close() {
            server.stop(0);
        }
    }

    /**
     * 基于 JDK HttpServer 的本地 Qdrant 哨兵服务：记录请求次数并在被意外调用时返回 503，用于断言零 Qdrant 交互。
     */
    public static final class LocalQdrantSentinelServer implements AutoCloseable {

        private final HttpServer server;
        private final AtomicInteger requestCount = new AtomicInteger(0);

        public LocalQdrantSentinelServer() throws IOException {
            this.server = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
            this.server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
            this.server.createContext("/", this::handle);
            this.server.start();
        }

        public String baseUrl() {
            return "http://localhost:" + server.getAddress().getPort();
        }

        public int requestCount() {
            return requestCount.get();
        }

        private void handle(HttpExchange exchange) throws IOException {
            requestCount.incrementAndGet();
            exchange.getRequestBody().readAllBytes();
            writeJson(exchange, 503, "{\"status\":\"sentinel_unexpected_qdrant_call\"}");
        }

        @Override
        public void close() {
            server.stop(0);
        }
    }

    /**
     * 未配置远程 Embedding 时的真实空实现，避免测试依赖外部向量服务。
     */
    public static final TextEmbeddingPort UNCONFIGURED_EMBEDDING = new TextEmbeddingPort() {
        @Override
        public boolean isConfigured() {
            return false;
        }

        @Override
        public List<float[]> embed(List<String> texts) {
            return List.of();
        }
    };

    public record EvalContext(
            DataSource dataSource,
            JdbcTemplate jdbc,
            Clock clock,
            TransactionTemplate transactionTemplate,
            AthenaProperties properties,
            OkHttpClient okHttpClient,
            ObjectStorageService objectStorageService,
            LocalOpenAiServer openAiServer,
            LocalQdrantSentinelServer qdrantSentinel,
            LlmClient openAiClient,
            ModelProfileService modelProfileService,
            LlmProviderService providerService,
            MemoryService memoryService,
            MemoryIndexService memoryIndexService,
            SessionPurgeService sessionPurgeService,
            RunSnapshotService runSnapshotService,
            ToolCallProjectionHelper toolCallProjectionHelper,
            RunService runService,
            EvalDatasetMapper datasetMapper,
            EvalCaseDraftMapper caseDraftMapper,
            EvalDatasetVersionMapper versionMapper,
            EvalVersionCaseMapper versionCaseMapper,
            EvalRunMapper evalRunMapper,
            EvalTrialMapper evalTrialMapper,
            EvalGraderResultMapper graderResultMapper,
            SessionMapper sessionMapper,
            SessionFileMapper sessionFileMapper,
            ConversationMessageMapper messageMapper,
            RunToolCallMapper toolCallMapper,
            RunMapper runMapper,
            RunInputRequestMapper runInputRequestMapper,
            UserMemoryMapper userMemoryMapper,
            UserMapper userMapper,
            ProjectMapper projectMapper,
            RuleGraderEvaluator ruleGraderEvaluator,
            LlmJudgeGrader llmJudgeGrader,
            EvalGraderEngine graderEngine,
            EvalDatasetService datasetService,
            EvalDatasetExchangeService datasetExchangeService,
            EvalRunService evalRunService,
            EvalReportService reportService,
            EvalSessionImportService sessionImportService) {

        public EvalGraderEngine graderEngineWithClock(Clock customClock) {
            return new EvalGraderEngine(
                    ruleGraderEvaluator, llmJudgeGrader, graderResultMapper, customClock);
        }

        public EvalRunService evalRunServiceWithClock(Clock customClock) {
            return new EvalRunService(
                    datasetService,
                    versionCaseMapper,
                    evalRunMapper,
                    evalTrialMapper,
                    graderResultMapper,
                    messageMapper,
                    toolCallMapper,
                    customClock,
                    userMapper);
        }

        public EvalReportService reportServiceWithClock(Clock customClock) {
            return new EvalReportService(
                    evalRunServiceWithClock(customClock),
                    datasetMapper,
                    versionMapper,
                    evalRunMapper,
                    evalTrialMapper,
                    versionCaseMapper,
                    graderResultMapper,
                    customClock);
        }
    }

    @FunctionalInterface
    public interface EvalAction {
        void run(EvalContext ctx) throws Exception;
    }

    @Configuration
    @EnableTransactionManagement(proxyTargetClass = true)
    static class EvalSpringConfig {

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
        SessionPurgeService sessionPurgeService(
                DatabaseMaintenanceMapper maintenanceMapper,
                ObjectStorageService objectStorageService) {
            return new SessionPurgeService(maintenanceMapper, objectStorageService);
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
        MemoryQdrantClient memoryQdrantClient(
                QdrantProperties qdrantProperties,
                EmbeddingProperties embeddingProperties,
                OkHttpClient okHttpClient) {
            return new MemoryQdrantClient(qdrantProperties, embeddingProperties, okHttpClient);
        }

        @Bean
        SearchTextTokenizer searchTextTokenizer() {
            return new ChineseTokenizer();
        }

        @Bean
        MemoryIndexService memoryIndexService(
                MemoryQdrantClient qdrantClient, SearchTextTokenizer tokenizer) {
            return new MemoryIndexService(qdrantClient, UNCONFIGURED_EMBEDDING, tokenizer);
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
                    runMapper,
                    runEventMapper,
                    redisTemplate,
                    clock,
                    streamProperties);
        }

        @Bean
        RunSnapshotService runSnapshotService(RunSnapshotMapper runSnapshotMapper) {
            return new RunSnapshotService(runSnapshotMapper);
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
        RunContextSnapshotStore runContextSnapshotStore(
                @Nullable StringRedisTemplate redisTemplate,
                Clock clock,
                RunWorkerProperties workerProperties) {
            return new RunContextSnapshotStore(redisTemplate, clock, workerProperties);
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
                RunContextSnapshotStore snapshotStore,
                RunWorkerProperties workerProps) {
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
                RunSnapshotService runSnapshotService,
                RunContextSnapshotStore snapshotStore) {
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
                    snapshotStore);
        }

        @Bean
        RuleGraderEvaluator ruleGraderEvaluator() {
            return new RuleGraderEvaluator();
        }

        @Bean
        LlmJudgeGrader llmJudgeGrader(
                ModelProfileService modelProfileService, LlmClient llmClient) {
            return new LlmJudgeGrader(modelProfileService, llmClient);
        }

        @Bean
        EvalGraderEngine evalGraderEngine(
                RuleGraderEvaluator ruleGraderEvaluator,
                LlmJudgeGrader llmJudgeGrader,
                EvalGraderResultMapper graderResultMapper,
                Clock clock) {
            return new EvalGraderEngine(
                    ruleGraderEvaluator, llmJudgeGrader, graderResultMapper, clock);
        }

        @Bean
        EvalDatasetService evalDatasetService(
                EvalDatasetMapper datasetMapper,
                EvalCaseDraftMapper caseDraftMapper,
                EvalDatasetVersionMapper versionMapper,
                EvalVersionCaseMapper versionCaseMapper,
                EvalRunMapper evalRunMapper,
                EvalTrialMapper evalTrialMapper,
                UserMemoryMapper userMemoryMapper,
                SessionMapper sessionMapper,
                SessionPurgeService sessionPurgeService,
                Clock clock,
                UserMapper userMapper) {
            return new EvalDatasetService(
                    datasetMapper,
                    caseDraftMapper,
                    versionMapper,
                    versionCaseMapper,
                    evalRunMapper,
                    evalTrialMapper,
                    userMemoryMapper,
                    sessionMapper,
                    sessionPurgeService,
                    clock,
                    userMapper);
        }

        @Bean
        EvalDatasetExchangeService evalDatasetExchangeService(
                EvalDatasetService datasetService,
                EvalVersionCaseMapper versionCaseMapper,
                EvalRunMapper evalRunMapper) {
            return new EvalDatasetExchangeService(datasetService, versionCaseMapper, evalRunMapper);
        }

        @Bean
        EvalRunService evalRunService(
                EvalDatasetService datasetService,
                EvalVersionCaseMapper versionCaseMapper,
                EvalRunMapper evalRunMapper,
                EvalTrialMapper evalTrialMapper,
                EvalGraderResultMapper graderResultMapper,
                ConversationMessageMapper messageMapper,
                RunToolCallMapper toolCallMapper,
                Clock clock,
                UserMapper userMapper) {
            return new EvalRunService(
                    datasetService,
                    versionCaseMapper,
                    evalRunMapper,
                    evalTrialMapper,
                    graderResultMapper,
                    messageMapper,
                    toolCallMapper,
                    clock,
                    userMapper);
        }

        @Bean
        EvalReportService evalReportService(
                EvalRunService evalRunService,
                EvalDatasetMapper datasetMapper,
                EvalDatasetVersionMapper versionMapper,
                EvalRunMapper evalRunMapper,
                EvalTrialMapper evalTrialMapper,
                EvalVersionCaseMapper versionCaseMapper,
                EvalGraderResultMapper graderResultMapper,
                Clock clock) {
            return new EvalReportService(
                    evalRunService,
                    datasetMapper,
                    versionMapper,
                    evalRunMapper,
                    evalTrialMapper,
                    versionCaseMapper,
                    graderResultMapper,
                    clock);
        }

        @Bean
        EvalSessionImportService evalSessionImportService(
                EvalDatasetService datasetService,
                EvalCaseDraftMapper caseDraftMapper,
                SessionMapper sessionMapper,
                ConversationMessageMapper messageMapper,
                RunToolCallMapper toolCallMapper,
                Clock clock) {
            return new EvalSessionImportService(
                    datasetService,
                    caseDraftMapper,
                    sessionMapper,
                    messageMapper,
                    toolCallMapper,
                    clock);
        }
    }

    public static void withIsolatedPg(String prefix, EvalAction action) throws Exception {
        withIsolatedEnvironment(
                prefix, false, Clock.fixed(DEFAULT_NOW, ZoneOffset.UTC), null, action);
    }

    public static void withIsolatedPg(String prefix, Clock clock, EvalAction action)
            throws Exception {
        withIsolatedEnvironment(prefix, false, clock, null, action);
    }

    public static void withIsolatedPgAndMinio(
            String prefix, Clock clock, Consumer<AthenaProperties> customizer, EvalAction action)
            throws Exception {
        withIsolatedEnvironment(prefix, true, clock, customizer, action);
    }

    private static void withIsolatedEnvironment(
            String prefix,
            boolean requireMinio,
            Clock clock,
            Consumer<AthenaProperties> customizer,
            EvalAction action)
            throws Exception {
        DbConnectionInfo db = loadDbConnectionInfo();
        if (!ensurePostgresReachable(db.url(), db.user(), db.password())) {
            return;
        }
        StorageProperties storageProps = requireMinio ? probeMinioOrSkip() : StorageProperties.defaults();
        if (requireMinio && storageProps == null) {
            return;
        }

        DriverManagerDataSource adminDs = new DriverManagerDataSource(db.url(), db.user(), db.password());
        JdbcTemplate adminJdbc = new JdbcTemplate(adminDs);
        String schema = prefix + "_" + UUID.randomUUID().toString().replace("-", "");
        adminJdbc.execute("CREATE SCHEMA " + schema);

        OkHttpClient okHttpClient = new OkHttpClient();
        ObjectStorageService objectStorageService = new ObjectStorageService(storageProps);
        JdbcTemplate jdbc = null;

        try (LocalOpenAiServer openAiServer = new LocalOpenAiServer();
                LocalQdrantSentinelServer qdrantSentinel = new LocalQdrantSentinelServer()) {
            String sep = db.url().contains("?") ? "&" : "?";
            DriverManagerDataSource ds = new DriverManagerDataSource(
                    db.url() + sep + "currentSchema=" + schema + ",public",
                    db.user(),
                    db.password());
            jdbc = new JdbcTemplate(ds);
            Flyway.configure()
                    .dataSource(ds)
                    .schemas(schema)
                    .defaultSchema(schema)
                    .locations("classpath:db/migration")
                    .load()
                    .migrate();

            SqlSessionTemplate sqlSession = createSqlSession(ds);
            AthenaProperties properties = new AthenaProperties();
            McpProperties mcpProperties = TestProperties.mcp()
                    .secretKey(TEST_MASTER_KEY_B64)
                    .secretKeyVersion(1)
                    .build();
            QdrantProperties qdrantProperties = TestProperties.qdrant()
                    .url(qdrantSentinel.baseUrl())
                    .memoryCollection("athena_eval_sentinel")
                    .timeoutSeconds(2)
                    .build();
            EmbeddingProperties embeddingProperties = TestProperties.embedding()
                    .dimensions(3)
                    .build();
            if (customizer != null) {
                customizer.accept(properties);
            }

            try (AnnotationConfigApplicationContext appCtx = new AnnotationConfigApplicationContext()) {
                appCtx.registerBean(DataSource.class, () -> ds);
                appCtx.registerBean(Clock.class, () -> clock);
                appCtx.registerBean(AthenaProperties.class, () -> properties);
                appCtx.registerBean(EvalProperties.class, EvalProperties::defaults);
                appCtx.registerBean(LlmProperties.class, LlmProperties::defaults);
                appCtx.registerBean(McpProperties.class, () -> mcpProperties);
                appCtx.registerBean(QdrantProperties.class, () -> qdrantProperties);
                appCtx.registerBean(EmbeddingProperties.class, () -> embeddingProperties);
                appCtx.registerBean(SecurityProperties.class, SecurityProperties::defaults);
                appCtx.registerBean(SkillProperties.class, SkillProperties::defaults);
                appCtx.registerBean(RunStreamProperties.class, RunStreamProperties::defaults);
                appCtx.registerBean(RunWorkerProperties.class, RunWorkerProperties::defaults);
                appCtx.registerBean(OkHttpClient.class, () -> okHttpClient);
                appCtx.registerBean(ObjectStorageService.class, () -> objectStorageService);
                registerMappers(appCtx, sqlSession);
                appCtx.register(EvalSpringConfig.class);
                appCtx.refresh();

                EvalContext ctx = new EvalContext(
                        ds,
                        jdbc,
                        clock,
                        appCtx.getBean(TransactionTemplate.class),
                        properties,
                        okHttpClient,
                        objectStorageService,
                        openAiServer,
                        qdrantSentinel,
                        appCtx.getBean(LlmClient.class),
                        appCtx.getBean(ModelProfileService.class),
                        appCtx.getBean(LlmProviderService.class),
                        appCtx.getBean(MemoryService.class),
                        appCtx.getBean(MemoryIndexService.class),
                        appCtx.getBean(SessionPurgeService.class),
                        appCtx.getBean(RunSnapshotService.class),
                        appCtx.getBean(ToolCallProjectionHelper.class),
                        appCtx.getBean(RunService.class),
                        appCtx.getBean(EvalDatasetMapper.class),
                        appCtx.getBean(EvalCaseDraftMapper.class),
                        appCtx.getBean(EvalDatasetVersionMapper.class),
                        appCtx.getBean(EvalVersionCaseMapper.class),
                        appCtx.getBean(EvalRunMapper.class),
                        appCtx.getBean(EvalTrialMapper.class),
                        appCtx.getBean(EvalGraderResultMapper.class),
                        appCtx.getBean(SessionMapper.class),
                        appCtx.getBean(SessionFileMapper.class),
                        appCtx.getBean(ConversationMessageMapper.class),
                        appCtx.getBean(RunToolCallMapper.class),
                        appCtx.getBean(RunMapper.class),
                        appCtx.getBean(RunInputRequestMapper.class),
                        appCtx.getBean(UserMemoryMapper.class),
                        appCtx.getBean(UserMapper.class),
                        appCtx.getBean(ProjectMapper.class),
                        appCtx.getBean(RuleGraderEvaluator.class),
                        appCtx.getBean(LlmJudgeGrader.class),
                        appCtx.getBean(EvalGraderEngine.class),
                        appCtx.getBean(EvalDatasetService.class),
                        appCtx.getBean(EvalDatasetExchangeService.class),
                        appCtx.getBean(EvalRunService.class),
                        appCtx.getBean(EvalReportService.class),
                        appCtx.getBean(EvalSessionImportService.class));
                action.run(ctx);
            }
        } finally {
            if (requireMinio) {
                cleanupSessionFileObjects(jdbc, objectStorageService);
            }
            okHttpClient.dispatcher().executorService().shutdown();
            okHttpClient.connectionPool().evictAll();
            adminJdbc.execute("DROP SCHEMA IF EXISTS " + schema + " CASCADE");
        }
    }

    public static AuthContext seedAdmin(JdbcTemplate jdbc, String userId, Instant now) {
        Timestamp ts = Timestamp.from(now);
        Timestamp expires = Timestamp.from(now.plus(Duration.ofDays(1)));
        String authSessionId = "ases_" + userId;
        jdbc.update(
                "INSERT INTO users (id, email, password_hash, display_name, status, role,"
                        + " auth_provider, created_at, updated_at)"
                        + " VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)"
                        + " ON CONFLICT (id) DO NOTHING",
                userId,
                userId + "@athena.test",
                "argon2id_test_placeholder",
                "Admin " + userId,
                UserStatus.ACTIVE.value(),
                UserRole.SUPER_ADMIN.value(),
                AuthProvider.LOCAL.value(),
                ts,
                ts);
        jdbc.update(
                "INSERT INTO auth_sessions (id, user_id, token_sha256, expires_at, created_at)"
                        + " VALUES (?, ?, ?, ?, ?)"
                        + " ON CONFLICT (id) DO NOTHING",
                authSessionId,
                userId,
                "hash_" + authSessionId,
                expires,
                ts);
        return new AuthContext(
                new AuthUser(
                        userId,
                        userId + "@athena.test",
                        "Admin " + userId,
                        UserStatus.ACTIVE,
                        UserRole.SUPER_ADMIN,
                        AuthProvider.LOCAL,
                        null,
                        null,
                        now,
                        now),
                authSessionId);
    }

    public static ModelProfileResponse seedDefaultModelProfile(
            EvalContext ctx, AuthContext admin, String name) {
        LlmProviderResponse provider = ctx.providerService()
                .createProvider(
                        admin,
                        new LlmProviderCreateRequest(
                                "Eval Provider " + name,
                                StandardOpenAiDriver.DRIVER_KEY,
                                "sk-eval-test-key",
                                "https://eval-judge.athena.test/v1",
                                null,
                                false))
                .provider();
        ModelProfileCreateRequest req = new ModelProfileCreateRequest(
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
                "Eval",
                "Eval test model",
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

    public static void seedCallExecutionMessage(
            JdbcTemplate jdbc,
            String id,
            String sessionId,
            String runId,
            long sequence,
            Instant now) {
        jdbc.update(
                "INSERT INTO execution_messages (id, session_id, run_id, thread_id, sequence,"
                        + " role, parts, created_at, metadata)"
                        + " VALUES (?, ?, ?, ?, ?, 'assistant', '[]'::jsonb, ?, '{}'::jsonb)",
                id,
                sessionId,
                runId,
                runId,
                sequence,
                Timestamp.from(now));
    }

    public static void ensureSystemPrompts(JdbcTemplate jdbc, Instant now) {
        Timestamp ts = Timestamp.from(now);
        ensurePromptKind(jdbc, "main", "spv_eval_main", "You are Athena.", ts);
    }

    private static void ensurePromptKind(
            JdbcTemplate jdbc, String kind, String versionId, String content, Timestamp ts) {
        Integer count = jdbc.queryForObject(
                "SELECT COUNT(*) FROM system_prompt_settings WHERE kind = ?",
                Integer.class,
                kind);
        if (count != null && count > 0) {
            return;
        }
        jdbc.update(
                "INSERT INTO system_prompt_versions (id, kind, content, created_at)"
                        + " VALUES (?, ?, ?, ?) ON CONFLICT (id) DO NOTHING",
                versionId,
                kind,
                content,
                ts);
        jdbc.update(
                "INSERT INTO system_prompt_settings (kind, current_version_id)"
                        + " VALUES (?, ?) ON CONFLICT (kind) DO NOTHING",
                kind,
                versionId);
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
                RunReasoningMapper.class,
                RunSnapshotMapper.class,
                SubagentMapper.class,
                McpToolMapper.class,
                SystemPromptSettingMapper.class,
                LlmModelProfileVersionMapper.class,
                LlmProviderMapper.class,
                LlmDefaultModelProfileMapper.class,
                LlmCompressionPolicyVersionMapper.class,
                LlmCurrentCompressionPolicyMapper.class,
                UserMemoryMapper.class,
                UserWorkProfileMapper.class,
                DatabaseMaintenanceMapper.class,
                SkillMapper.class,
                SkillVersionMapper.class,
                SkillExecutionMapper.class,
                EvalDatasetMapper.class,
                EvalCaseDraftMapper.class,
                EvalDatasetVersionMapper.class,
                EvalVersionCaseMapper.class,
                EvalRunMapper.class,
                EvalTrialMapper.class,
                EvalGraderResultMapper.class);
    }

    private static SqlSessionTemplate createSqlSession(DataSource ds) throws Exception {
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
        factoryBean.setPlugins(interceptor);

        GlobalConfig globalConfig = new GlobalConfig();
        GlobalConfig.DbConfig dbConfig = new GlobalConfig.DbConfig();
        dbConfig.setIdType(IdType.INPUT);
        globalConfig.setDbConfig(dbConfig);
        factoryBean.setGlobalConfig(globalConfig);

        SqlSessionFactory factory = Objects.requireNonNull(factoryBean.getObject());
        return new SqlSessionTemplate(factory);
    }

    private static void writeJson(HttpExchange exchange, int status, String json)
            throws IOException {
        byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream os = exchange.getResponseBody()) {
            os.write(bytes);
        }
    }

    private record DbConnectionInfo(String url, String user, String password) {
    }

    private static DbConnectionInfo loadDbConnectionInfo() {
        YamlPropertiesFactoryBean yaml = new YamlPropertiesFactoryBean();
        yaml.setResources(new ClassPathResource("application.yml"));
        Properties defaults = Objects.requireNonNull(yaml.getObject());
        StandardEnvironment env = new StandardEnvironment();
        String baseUrl = env.resolvePlaceholders(defaults.getProperty("spring.datasource.url"));
        String user = env.resolvePlaceholders(defaults.getProperty("spring.datasource.username"));
        String pass = env.resolvePlaceholders(defaults.getProperty("spring.datasource.password"));
        return new DbConnectionInfo(baseUrl, user, pass);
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
                fail(
                        "PostgreSQL is required for integration tests ("
                                + url
                                + "): "
                                + e.getMessage(),
                        e);
            }
            Assumptions.assumeTrue(false, "PostgreSQL unavailable: " + e.getMessage());
            return false;
        }
    }

    private static StorageProperties probeMinioOrSkip() throws IOException {
        StandardEnvironment env = new StandardEnvironment();
        List<PropertySource<?>> yamlSources = new YamlPropertySourceLoader()
                .load("application.yml", new ClassPathResource("application.yml"));
        for (PropertySource<?> source : yamlSources) {
            env.getPropertySources().addLast(source);
        }
        StorageProperties storageProps = Binder.get(env).bind("athena.storage", StorageProperties.class).orElseGet(StorageProperties::defaults);
        String endpoint = storageProps.endpoint().trim();
        String fullEndpoint = endpoint.startsWith("http://") || endpoint.startsWith("https://")
                ? endpoint
                : (storageProps.secure() ? "https://" : "http://") + endpoint;

        OkHttpClient probeHttp = new OkHttpClient.Builder()
                .connectTimeout(Duration.ofSeconds(2))
                .readTimeout(Duration.ofSeconds(5))
                .writeTimeout(Duration.ofSeconds(5))
                .build();
        try {
            MinioClient adminClient = MinioClient.builder()
                    .endpoint(fullEndpoint)
                    .credentials(storageProps.accessKey(), storageProps.secretKey())
                    .httpClient(probeHttp)
                    .build();
            try {
                boolean exists = adminClient.bucketExists(
                        BucketExistsArgs.builder().bucket(storageProps.bucket()).build());
                if (!exists) {
                    adminClient.makeBucket(
                            MakeBucketArgs.builder().bucket(storageProps.bucket()).build());
                }
                return storageProps;
            } catch (Exception e) {
                if (isRequired(REQUIRE_MINIO_PROPERTY, REQUIRE_MINIO_ENV)) {
                    fail(
                            "MinIO is required for integration tests ("
                                    + fullEndpoint
                                    + "): "
                                    + e.getMessage(),
                            e);
                }
                Assumptions.assumeTrue(false, "MinIO unavailable: " + e.getMessage());
                return null;
            }
        } finally {
            probeHttp.dispatcher().executorService().shutdown();
            probeHttp.connectionPool().evictAll();
        }
    }

    private static void cleanupSessionFileObjects(
            JdbcTemplate jdbc, ObjectStorageService objectStorageService) {
        if (jdbc == null) {
            return;
        }
        try {
            List<String> keys = jdbc.queryForList(
                    "SELECT object_key FROM session_files WHERE object_key IS NOT NULL"
                            + " UNION SELECT extracted_text_object_key FROM session_files"
                            + " WHERE extracted_text_object_key IS NOT NULL",
                    String.class);
            for (String key : keys) {
                if (key != null && !key.isBlank()) {
                    try {
                        objectStorageService.delete(key);
                    } catch (Exception ignored) {
                    }
                }
            }
        } catch (Exception ignored) {
        }
    }

    private static boolean isRequired(String sysProp, String envVar) {
        return Boolean.parseBoolean(System.getProperty(sysProp))
                || "true".equalsIgnoreCase(System.getenv(envVar))
                || "true".equalsIgnoreCase(System.getenv("CI"));
    }
}
