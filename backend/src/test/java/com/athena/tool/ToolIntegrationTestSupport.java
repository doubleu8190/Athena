package com.athena.tool;

import static org.junit.jupiter.api.Assertions.fail;

import com.athena.access.mapper.ResourceVisibilityGrantMapper;
import com.athena.access.service.AccessPolicyService;
import com.athena.auth.mapper.AuthSessionMapper;
import com.athena.auth.service.SuperAdminSessionVerifier;
import com.athena.common.JsonSchemaArgumentsValidator;
import com.athena.common.TextEmbeddingPort;
import com.athena.config.TestProperties;
import com.athena.config.properties.EmbeddingProperties;
import com.athena.config.properties.LlmProperties;
import com.athena.config.properties.QdrantProperties;
import com.athena.config.JacksonConfig;
import com.athena.config.properties.McpProperties;
import com.athena.config.properties.SandboxProperties;
import com.athena.config.properties.SecurityProperties;
import com.athena.config.properties.SkillProperties;
import com.athena.config.properties.StorageProperties;
import com.athena.config.properties.ToolProperties;
import com.athena.file.mapper.SessionFileMapper;
import com.athena.file.service.SessionFileService;
import com.athena.knowledge.pipeline.ChineseTokenizer;
import com.athena.llm.LlmGatewayTestFactory;
import com.athena.llm.client.LlmClient;
import com.athena.llm.mapper.LlmCompressionPolicyVersionMapper;
import com.athena.llm.mapper.LlmCurrentCompressionPolicyMapper;
import com.athena.llm.mapper.LlmDefaultModelProfileMapper;
import com.athena.llm.mapper.LlmModelProfileVersionMapper;
import com.athena.llm.mapper.LlmProviderMapper;
import com.athena.llm.provider.LlmProviderDriverRegistry;
import com.athena.llm.service.ModelProfileService;
import com.athena.mcp.client.McpTransportClient;
import com.athena.mcp.mapper.McpServerMapper;
import com.athena.mcp.mapper.McpToolMapper;
import com.athena.mcp.service.McpService;
import com.athena.memory.client.MemoryQdrantClient;
import com.athena.memory.service.MemoryIndexService;
import com.athena.memory.service.MemoryService;
import com.athena.org.enums.DepartmentStatus;
import com.athena.org.mapper.DepartmentMapper;
import com.athena.org.mapper.DeptAdminScopeMapper;
import com.athena.org.mapper.UserDepartmentMapper;
import com.athena.org.mapper.UserMapper;
import com.athena.preference.mapper.UserMemoryMapper;
import com.athena.preference.mapper.UserWorkProfileMapper;
import com.athena.project.mapper.ProjectMapper;
import com.athena.message.mapper.ConversationMessageMapper;
import com.athena.message.mapper.ExecutionMessageMapper;
import com.athena.run.mapper.RunMapper;
import com.athena.run.mapper.RunSnapshotMapper;
import com.athena.run.mapper.RunToolCallMapper;
import com.athena.run.service.RunSnapshotService;
import com.athena.run.mapper.SessionContextEpisodeMapper;
import com.athena.run.service.SessionHistoryRecallService;
import com.athena.run.worker.RunEntityToolRunResolver;
import com.athena.sandbox.LocalProcessSandboxClient;
import com.athena.sandbox.SandboxExecutionClient;
import com.athena.sandbox.SandboxModels.SandboxExecutionRequest;
import com.athena.sandbox.SandboxModels.SandboxExecutionResult;
import com.athena.sandbox.SandboxToolExecutor;
import com.athena.security.crypto.SecretCipher;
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
import com.athena.skill.runtime.SkillScriptExecutor;
import com.athena.skill.service.SkillService;
import com.athena.storage.ObjectStorageService;
import com.athena.subagent.mapper.SubagentMapper;
import com.athena.subagent.service.SubagentService;
import com.athena.tool.controller.ToolController;
import com.athena.tool.runtime.AthenaToolExecutionBridge;
import com.athena.tool.runtime.BuiltinCoreToolProvider;
import com.athena.tool.runtime.BuiltinToolExecutor;
import com.athena.tool.runtime.McpIdentityArgumentBinder;
import com.athena.tool.runtime.McpToolProvider;
import com.athena.tool.runtime.SandboxToolProvider;
import com.athena.tool.runtime.SkillToolProvider;
import com.athena.tool.runtime.SubagentToolProvider;
import com.athena.tool.runtime.ToolArgumentsValidator;
import com.athena.tool.runtime.ToolExecutionBridge.ToolExecutionResult;
import com.athena.tool.runtime.ToolRetryExecutor;
import com.athena.tool.service.ApprovalSummaryTemplateGenerator;
import com.athena.tool.service.ToolApprovalFormatter;
import com.athena.tool.service.ToolGovernanceService;
import com.athena.web.GlobalExceptionHandler;
import com.baomidou.mybatisplus.annotation.DbType;
import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.config.GlobalConfig;
import com.baomidou.mybatisplus.core.handlers.MybatisEnumTypeHandler;
import com.baomidou.mybatisplus.extension.plugins.MybatisPlusInterceptor;
import com.baomidou.mybatisplus.extension.plugins.inner.PaginationInnerInterceptor;
import com.baomidou.mybatisplus.extension.spring.MybatisSqlSessionFactoryBean;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.fasterxml.jackson.databind.SerializationFeature;
import io.minio.BucketExistsArgs;
import io.minio.MakeBucketArgs;
import io.minio.MinioClient;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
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
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Properties;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import javax.sql.DataSource;
import okhttp3.OkHttpClient;
import org.apache.ibatis.session.SqlSessionFactory;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Assumptions;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.beans.factory.config.YamlPropertiesFactoryBean;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.PropertySource;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.io.ClassPathResource;
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.EnableTransactionManagement;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * tool 模块真实 PostgreSQL 隔离 Schema + 真实 MinIO + 真实本地沙盒 + 真实 /bin/sh Stdio MCP 子进程集成测试支撑类（0 Mock / 0 Proxy）。
 */
public final class ToolIntegrationTestSupport {

    public static final Instant DEFAULT_NOW = Instant.parse("2026-06-01T00:00:00Z");
    public static final byte[] TEST_SECRET_KEY =
            "0123456789abcdef0123456789abcdef".getBytes(StandardCharsets.UTF_8);

    private static final String REQUIRE_POSTGRES_PROPERTY = "athena.it.require-postgres";
    private static final String REQUIRE_POSTGRES_ENV = "ATHENA_IT_REQUIRE_POSTGRES";
    private static final String REQUIRE_MINIO_PROPERTY = "athena.it.require-minio";
    private static final String REQUIRE_MINIO_ENV = "ATHENA_IT_REQUIRE_MINIO";

    private ToolIntegrationTestSupport() {}

    /**
     * 可控隔离标记的真实本地进程沙盒客户端（直接复用 LocalProcessSandboxClient，不引入任何 Mock/Proxy）。
     */
    public static final class ToggleableLocalSandboxClient implements SandboxExecutionClient {

        private final LocalProcessSandboxClient delegate;
        private final AtomicBoolean isolatedAvailable;

        public ToggleableLocalSandboxClient(
                SandboxProperties sandboxProperties,
                SkillProperties skillProperties,
                boolean initialIsolatedAvailable) {
            this.delegate = new LocalProcessSandboxClient(sandboxProperties, skillProperties);
            this.isolatedAvailable = new AtomicBoolean(initialIsolatedAvailable);
        }

        public void setIsolatedAvailable(boolean available) {
            isolatedAvailable.set(available);
        }

        @Override
        public boolean isRemote() {
            return isolatedAvailable.get();
        }

        @Override
        public boolean isIsolatedRuntimeAvailable() {
            return isolatedAvailable.get();
        }

        @Override
        public SandboxExecutionResult execute(SandboxExecutionRequest request) {
            return delegate.execute(request);
        }
    }

    /**
     * PG 降级模式嵌入端口（未配置外部向量服务时安全跳过 Qdrant 写入，使 MemoryService 走真实 PostgreSQL 事务与检索）。
     */
    private static final class DisabledEmbeddingPort implements TextEmbeddingPort {

        @Override
        public boolean isConfigured() {
            return false;
        }

        @Override
        public List<float[]> embed(List<String> texts) {
            return List.of();
        }
    }

    public record PgToolGovernanceContext(
            DataSource dataSource,
            JdbcTemplate jdbc,
            Clock clock,
            TransactionTemplate transactionTemplate,
            SecurityProperties securityProperties,
            McpServerMapper mcpServerMapper,
            McpToolMapper mcpToolMapper,
            UserMapper userMapper,
            AccessPolicyService accessPolicyService,
            ToolGovernanceService toolGovernanceService,
            ToolApprovalFormatter approvalFormatter,
            McpIdentityArgumentBinder identityBinder,
            MockMvc mockMvc,
            ModelProfileService modelProfileService) {}

    public static final class ToolTestPropsBuilder {
        private final TestProperties.McpBuilder mcp =
                TestProperties.mcp()
                        .secretKey(Base64.getEncoder().encodeToString(TEST_SECRET_KEY))
                        .secretKeyVersion(1)
                        .stdioBaseEnvNames("PATH")
                        .deadlineSeconds(10)
                        .maxResponseBytes(2 * 1024 * 1024);
        private final TestProperties.SandboxBuilder sandbox = TestProperties.sandbox();
        private final TestProperties.SecurityBuilder security = TestProperties.security();
        private final TestProperties.SkillBuilder skill = TestProperties.skill();
        private final TestProperties.ToolBuilder tool = TestProperties.tool();

        public TestProperties.McpBuilder mcp() {
            return mcp;
        }

        public TestProperties.SandboxBuilder sandbox() {
            return sandbox;
        }

        public TestProperties.SecurityBuilder security() {
            return security;
        }

        public TestProperties.SkillBuilder skill() {
            return skill;
        }

        public TestProperties.ToolBuilder tool() {
            return tool;
        }
    }

    public record FullToolContext(
            DataSource dataSource,
            JdbcTemplate jdbc,
            Clock clock,
            TransactionTemplate transactionTemplate,
            ToolProperties toolProperties,
            SandboxProperties sandboxProperties,
            ToggleableLocalSandboxClient sandboxClient,
            ObjectStorageService objectStorageService,
            AccessPolicyService accessPolicyService,
            UserMapper userMapper,
            SessionMapper sessionMapper,
            SessionFileMapper sessionFileMapper,
            McpServerMapper mcpServerMapper,
            McpToolMapper mcpToolMapper,
            RunMapper runMapper,
            RunSnapshotMapper runSnapshotMapper,
            SkillMapper skillMapper,
            SkillVersionMapper skillVersionMapper,
            SubagentMapper subagentMapper,
            McpService mcpService,
            McpTransportClient mcpTransportClient,
            MemoryService memoryService,
            SessionFileService sessionFileService,
            SessionHistoryRecallService historyRecallService,
            SkillService skillService,
            SkillScriptExecutor skillScriptExecutor,
            SubagentService subagentService,
            SandboxToolExecutor sandboxToolExecutor,
            RunSnapshotService runSnapshotService,
            RunEntityToolRunResolver runResolver,
            ToolApprovalFormatter approvalFormatter,
            ToolArgumentsValidator argumentsValidator,
            McpIdentityArgumentBinder identityBinder,
            ToolRetryExecutor retryExecutor,
            BuiltinToolExecutor builtinToolExecutor,
            AthenaToolExecutionBridge bridge) {

        public AthenaToolExecutionBridge bridgeWithKnowledgeHook(
                BuiltinToolExecutor.KnowledgeSearchHook customHook) {
            BuiltinToolExecutor customBuiltin =
                    new BuiltinToolExecutor(
                            sessionFileService,
                            customHook,
                            historyRecallService,
                            memoryService,
                            toolProperties);
            return new AthenaToolExecutionBridge(
                    List.of(
                            new BuiltinCoreToolProvider(
                                    customBuiltin,
                                    sessionMapper,
                                    argumentsValidator,
                                    retryExecutor),
                            new SandboxToolProvider(
                                    sandboxToolExecutor,
                                    sandboxProperties,
                                    argumentsValidator),
                            new McpToolProvider(
                                    mcpServerMapper,
                                    mcpToolMapper,
                                    mcpService,
                                    mcpTransportClient,
                                    accessPolicyService,
                                    approvalFormatter,
                                    argumentsValidator,
                                    identityBinder,
                                    retryExecutor),
                            new SkillToolProvider(
                                    skillService,
                                    skillScriptExecutor,
                                    sessionFileMapper,
                                    approvalFormatter,
                                    argumentsValidator),
                            new SubagentToolProvider(subagentService, argumentsValidator)),
                    runResolver);
        }
    }

    @FunctionalInterface
    public interface PgGovernanceAction {
        void run(PgToolGovernanceContext ctx) throws Exception;
    }

    @FunctionalInterface
    public interface FullToolAction {
        void run(FullToolContext ctx) throws Exception;
    }

    @Configuration
    @EnableTransactionManagement(proxyTargetClass = true)
    static class GovernanceSpringConfig {

        @Bean
        PlatformTransactionManager transactionManager(DataSource dataSource) {
            return new DataSourceTransactionManager(dataSource);
        }

        @Bean
        TransactionTemplate transactionTemplate(PlatformTransactionManager txManager) {
            return new TransactionTemplate(txManager);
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
        ToolGovernanceService toolGovernanceService(
                McpServerMapper serverMapper,
                McpToolMapper toolMapper,
                AuthSessionMapper authSessionMapper,
                UserMapper userMapper,
                TransactionTemplate transactionTemplate,
                Clock clock,
                ApprovalSummaryTemplateGenerator approvalSummaryTemplateGenerator) {
            return new ToolGovernanceService(
                    serverMapper,
                    toolMapper,
                    new SuperAdminSessionVerifier(authSessionMapper, userMapper, clock),
                    transactionTemplate,
                    approvalSummaryTemplateGenerator);
        }

        @Bean
        LlmProviderDriverRegistry llmProviderDriverRegistry(OkHttpClient okHttpClient) {
            return LlmGatewayTestFactory.createDriverRegistry(
                    okHttpClient, JacksonConfig.sharedJsonMapper());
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
        ApprovalSummaryTemplateGenerator approvalSummaryTemplateGenerator(
                ModelProfileService modelProfileService, LlmClient llmClient) {
            return new ApprovalSummaryTemplateGenerator(modelProfileService, llmClient);
        }
    }

    @Configuration
    @EnableTransactionManagement(proxyTargetClass = true)
    static class FullToolSpringConfig {

        @Bean
        PlatformTransactionManager transactionManager(DataSource dataSource) {
            return new DataSourceTransactionManager(dataSource);
        }

        @Bean
        TransactionTemplate transactionTemplate(PlatformTransactionManager txManager) {
            return new TransactionTemplate(txManager);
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
        McpService mcpService(
                McpServerMapper serverMapper,
                McpToolMapper toolMapper,
                AccessPolicyService accessPolicyService,
                McpTransportClient transportClient,
                AuthSessionMapper authSessionMapper,
                UserMapper userMapper,
                TransactionTemplate transactionTemplate,
                McpProperties mcpProperties,
                Clock clock) {
            return new McpService(
                    serverMapper,
                    toolMapper,
                    accessPolicyService,
                    transportClient,
                    new SuperAdminSessionVerifier(authSessionMapper, userMapper, clock),
                    transactionTemplate,
                    mcpProperties,
                    clock);
        }

        @Bean
        MemoryIndexService memoryIndexService(OkHttpClient okHttpClient) {
            return new MemoryIndexService(
                    new MemoryQdrantClient(
                            QdrantProperties.defaults(), EmbeddingProperties.defaults(), okHttpClient),
                    new DisabledEmbeddingPort(),
                    new ChineseTokenizer());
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
        SessionFileService sessionFileService(
                SessionFileMapper sessionFileMapper,
                SessionMapper sessionMapper,
                ObjectStorageService objectStorageService,
                TransactionTemplate transactionTemplate,
                Clock clock) {
            return new SessionFileService(
                    sessionFileMapper,
                    sessionMapper,
                    objectStorageService,
                    transactionTemplate,
                    clock);
        }

        @Bean
        SessionHistoryRecallService sessionHistoryRecallService(
                SessionMapper sessionMapper,
                RunMapper runMapper,
                ConversationMessageMapper conversationMessageMapper,
                ExecutionMessageMapper executionMessageMapper,
                RunToolCallMapper runToolCallMapper,
                SessionContextEpisodeMapper episodeMapper,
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
        SandboxToolExecutor sandboxToolExecutor(
                SandboxProperties sandboxProperties,
                SandboxExecutionClient sandboxExecutionClient,
                SessionFileMapper sessionFileMapper,
                SessionFileService sessionFileService,
                ObjectStorageService objectStorageService) {
            return new SandboxToolExecutor(
                    sandboxProperties,
                    sandboxExecutionClient,
                    sessionFileMapper,
                    sessionFileService,
                    objectStorageService);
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
        SkillScriptExecutor skillScriptExecutor(
                SkillProperties skillProperties,
                SkillPackageService packageService,
                ObjectStorageService objectStorageService,
                SkillExecutionMapper executionMapper,
                JsonSchemaArgumentsValidator argumentsValidator,
                SandboxExecutionClient sandboxExecutionClient,
                SandboxToolExecutor sandboxToolExecutor) {
            return new SkillScriptExecutor(
                    skillProperties,
                    packageService,
                    objectStorageService,
                    executionMapper,
                    argumentsValidator,
                    sandboxExecutionClient,
                    sandboxToolExecutor);
        }

        @Bean
        SubagentService subagentService(
                SubagentMapper subagentMapper,
                LlmModelProfileVersionMapper modelProfileVersionMapper,
                AccessPolicyService accessPolicyService) {
            return new SubagentService(
                    subagentMapper, modelProfileVersionMapper, accessPolicyService);
        }

        @Bean
        RunSnapshotService runSnapshotService(RunSnapshotMapper runSnapshotMapper) {
            return new RunSnapshotService(runSnapshotMapper);
        }

        @Bean
        RunEntityToolRunResolver runEntityToolRunResolver(
                RunMapper runMapper, RunSnapshotService runSnapshotService) {
            return new RunEntityToolRunResolver(runMapper, runSnapshotService);
        }

        @Bean
        ToolApprovalFormatter toolApprovalFormatter() {
            return new ToolApprovalFormatter();
        }

        @Bean
        ToolArgumentsValidator toolArgumentsValidator() {
            return new ToolArgumentsValidator();
        }

        @Bean
        McpIdentityArgumentBinder mcpIdentityArgumentBinder(
                UserMapper userMapper, SecurityProperties securityProperties) {
            return new McpIdentityArgumentBinder(userMapper, securityProperties);
        }

        @Bean
        ToolRetryExecutor toolRetryExecutor(ToolProperties toolProperties) {
            return new ToolRetryExecutor(toolProperties);
        }

        @Bean
        BuiltinToolExecutor builtinToolExecutor(
                SessionFileService sessionFileService,
                SessionHistoryRecallService historyRecallService,
                MemoryService memoryService,
                ToolProperties toolProperties) {
            BuiltinToolExecutor.KnowledgeSearchHook defaultHook =
                    (ctx, args) ->
                            BuiltinToolExecutor.okResult(
                                    "knowledge_searched",
                                    "检索完成",
                                    Map.of("query", args.getOrDefault("query", "")));
            return new BuiltinToolExecutor(
                    sessionFileService,
                    defaultHook,
                    historyRecallService,
                    memoryService,
                    toolProperties);
        }

        @Bean
        AthenaToolExecutionBridge athenaToolExecutionBridge(
                BuiltinToolExecutor builtinToolExecutor,
                SessionMapper sessionMapper,
                ToolArgumentsValidator argumentsValidator,
                ToolRetryExecutor retryExecutor,
                SandboxToolExecutor sandboxToolExecutor,
                SandboxProperties sandboxProperties,
                McpServerMapper mcpServerMapper,
                McpToolMapper mcpToolMapper,
                McpService mcpService,
                McpTransportClient mcpTransportClient,
                AccessPolicyService accessPolicyService,
                ToolApprovalFormatter approvalFormatter,
                McpIdentityArgumentBinder identityBinder,
                SkillService skillService,
                SkillScriptExecutor skillScriptExecutor,
                SessionFileMapper sessionFileMapper,
                SubagentService subagentService,
                RunEntityToolRunResolver runResolver) {
            return new AthenaToolExecutionBridge(
                    List.of(
                            new BuiltinCoreToolProvider(
                                    builtinToolExecutor,
                                    sessionMapper,
                                    argumentsValidator,
                                    retryExecutor),
                            new SandboxToolProvider(
                                    sandboxToolExecutor, sandboxProperties, argumentsValidator),
                            new McpToolProvider(
                                    mcpServerMapper,
                                    mcpToolMapper,
                                    mcpService,
                                    mcpTransportClient,
                                    accessPolicyService,
                                    approvalFormatter,
                                    argumentsValidator,
                                    identityBinder,
                                    retryExecutor),
                            new SkillToolProvider(
                                    skillService,
                                    skillScriptExecutor,
                                    sessionFileMapper,
                                    approvalFormatter,
                                    argumentsValidator),
                            new SubagentToolProvider(subagentService, argumentsValidator)),
                    runResolver);
        }
    }

    public static void withIsolatedPg(String prefix, PgGovernanceAction action) throws Exception {
        withIsolatedPg(prefix, null, action);
    }

    public static void withIsolatedPg(
            String prefix,
            Consumer<TestProperties.SecurityBuilder> securityCustomizer,
            PgGovernanceAction action)
            throws Exception {
        DbConnectionInfo db = loadDbConnectionInfo();
        if (!ensurePostgresReachable(db.url(), db.user(), db.password())) {
            return;
        }
        DriverManagerDataSource adminDs =
                new DriverManagerDataSource(db.url(), db.user(), db.password());
        JdbcTemplate adminJdbc = new JdbcTemplate(adminDs);
        String schema = prefix + "_" + UUID.randomUUID().toString().replace("-", "");
        adminJdbc.execute("CREATE SCHEMA " + schema);
        OkHttpClient okHttpClient = new OkHttpClient();
        try {
            String sep = db.url().contains("?") ? "&" : "?";
            DriverManagerDataSource ds =
                    new DriverManagerDataSource(
                            db.url() + sep + "currentSchema=" + schema + ",public",
                            db.user(),
                            db.password());
            JdbcTemplate jdbc = new JdbcTemplate(ds);
            Flyway.configure()
                    .dataSource(ds)
                    .schemas(schema)
                    .defaultSchema(schema)
                    .locations("classpath:db/migration")
                    .load()
                    .migrate();

            SqlSessionTemplate sqlSession =
                    createSqlSession(
                            ds,
                            List.of(
                                    McpServerMapper.class,
                                    McpToolMapper.class,
                                    UserMapper.class,
                                    DepartmentMapper.class,
                                    UserDepartmentMapper.class,
                                    DeptAdminScopeMapper.class,
                                    ResourceVisibilityGrantMapper.class,
                                    AuthSessionMapper.class,
                                    LlmModelProfileVersionMapper.class,
                                    LlmProviderMapper.class,
                                    LlmDefaultModelProfileMapper.class,
                                    LlmCompressionPolicyVersionMapper.class,
                                    LlmCurrentCompressionPolicyMapper.class));
            Clock clock = Clock.fixed(DEFAULT_NOW, ZoneOffset.UTC);
            TestProperties.SecurityBuilder securityBuilder = TestProperties.security();
            if (securityCustomizer != null) {
                securityCustomizer.accept(securityBuilder);
            }
            SecurityProperties securityProperties = securityBuilder.build();
            McpProperties mcpProperties = new ToolTestPropsBuilder().mcp().build();
            LlmProperties llmProperties = LlmProperties.defaults();

            try (AnnotationConfigApplicationContext appCtx =
                    new AnnotationConfigApplicationContext()) {
                appCtx.registerBean(DataSource.class, () -> ds);
                appCtx.registerBean(Clock.class, () -> clock);
                appCtx.registerBean(McpProperties.class, () -> mcpProperties);
                appCtx.registerBean(LlmProperties.class, () -> llmProperties);
                appCtx.registerBean(OkHttpClient.class, () -> okHttpClient);
                appCtx.registerBean(
                        McpServerMapper.class,
                        () -> sqlSession.getMapper(McpServerMapper.class));
                appCtx.registerBean(
                        McpToolMapper.class, () -> sqlSession.getMapper(McpToolMapper.class));
                appCtx.registerBean(UserMapper.class, () -> sqlSession.getMapper(UserMapper.class));
                appCtx.registerBean(
                        DepartmentMapper.class,
                        () -> sqlSession.getMapper(DepartmentMapper.class));
                appCtx.registerBean(
                        UserDepartmentMapper.class,
                        () -> sqlSession.getMapper(UserDepartmentMapper.class));
                appCtx.registerBean(
                        DeptAdminScopeMapper.class,
                        () -> sqlSession.getMapper(DeptAdminScopeMapper.class));
                appCtx.registerBean(
                        ResourceVisibilityGrantMapper.class,
                        () -> sqlSession.getMapper(ResourceVisibilityGrantMapper.class));
                appCtx.registerBean(
                        AuthSessionMapper.class,
                        () -> sqlSession.getMapper(AuthSessionMapper.class));
                appCtx.registerBean(
                        LlmModelProfileVersionMapper.class,
                        () -> sqlSession.getMapper(LlmModelProfileVersionMapper.class));
                appCtx.registerBean(
                        LlmProviderMapper.class,
                        () -> sqlSession.getMapper(LlmProviderMapper.class));
                appCtx.registerBean(
                        LlmDefaultModelProfileMapper.class,
                        () -> sqlSession.getMapper(LlmDefaultModelProfileMapper.class));
                appCtx.registerBean(
                        LlmCompressionPolicyVersionMapper.class,
                        () -> sqlSession.getMapper(LlmCompressionPolicyVersionMapper.class));
                appCtx.registerBean(
                        LlmCurrentCompressionPolicyMapper.class,
                        () -> sqlSession.getMapper(LlmCurrentCompressionPolicyMapper.class));
                appCtx.register(GovernanceSpringConfig.class);
                appCtx.refresh();

                ToolGovernanceService governanceService =
                        appCtx.getBean(ToolGovernanceService.class);
                UserMapper userMapper = appCtx.getBean(UserMapper.class);
                PgToolGovernanceContext ctx =
                        new PgToolGovernanceContext(
                                ds,
                                jdbc,
                                clock,
                                appCtx.getBean(TransactionTemplate.class),
                                securityProperties,
                                appCtx.getBean(McpServerMapper.class),
                                appCtx.getBean(McpToolMapper.class),
                                userMapper,
                                appCtx.getBean(AccessPolicyService.class),
                                governanceService,
                                new ToolApprovalFormatter(),
                                new McpIdentityArgumentBinder(userMapper, securityProperties),
                                buildToolMockMvc(governanceService),
                                appCtx.getBean(ModelProfileService.class));
                action.run(ctx);
            }
        } finally {
            okHttpClient.dispatcher().executorService().shutdown();
            okHttpClient.connectionPool().evictAll();
            adminJdbc.execute("DROP SCHEMA IF EXISTS " + schema + " CASCADE");
        }
    }

    public static void withIsolatedPgAndMinio(
            String prefix,
            Consumer<ToolTestPropsBuilder> propsCustomizer,
            FullToolAction action)
            throws Exception {
        DbConnectionInfo db = loadDbConnectionInfo();
        if (!ensurePostgresReachable(db.url(), db.user(), db.password())) {
            return;
        }
        StorageProperties storageProps = probeMinioOrSkip();
        if (storageProps == null) {
            return;
        }
        DriverManagerDataSource adminDs =
                new DriverManagerDataSource(db.url(), db.user(), db.password());
        JdbcTemplate adminJdbc = new JdbcTemplate(adminDs);
        String schema = prefix + "_" + UUID.randomUUID().toString().replace("-", "");
        adminJdbc.execute("CREATE SCHEMA " + schema);
        ObjectStorageService objectStorageService = new ObjectStorageService(storageProps);
        OkHttpClient okHttpClient = new OkHttpClient();
        JdbcTemplate jdbc = null;
        try {
            String sep = db.url().contains("?") ? "&" : "?";
            DriverManagerDataSource ds =
                    new DriverManagerDataSource(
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

            SqlSessionTemplate sqlSession =
                    createSqlSession(
                            ds,
                            List.of(
                                    UserMapper.class,
                                    DepartmentMapper.class,
                                    UserDepartmentMapper.class,
                                    DeptAdminScopeMapper.class,
                                    ResourceVisibilityGrantMapper.class,
                                    AuthSessionMapper.class,
                                    ProjectMapper.class,
                                    UserMemoryMapper.class,
                                    UserWorkProfileMapper.class,
                                    SessionMapper.class,
                                    SessionFileMapper.class,
                                    McpServerMapper.class,
                                    McpToolMapper.class,
                                    RunMapper.class,
                                    RunSnapshotMapper.class,
                                    ConversationMessageMapper.class,
                                    ExecutionMessageMapper.class,
                                    RunToolCallMapper.class,
                                    SessionContextEpisodeMapper.class,
                                    SkillMapper.class,
                                    SkillVersionMapper.class,
                                    SkillExecutionMapper.class,
                                    SubagentMapper.class,
                                    LlmModelProfileVersionMapper.class));

            ToolTestPropsBuilder propsBuilder = new ToolTestPropsBuilder();
            if (propsCustomizer != null) {
                propsCustomizer.accept(propsBuilder);
            }
            McpProperties mcpProperties = propsBuilder.mcp().build();
            SandboxProperties sandboxProperties = propsBuilder.sandbox().build();
            SecurityProperties securityProperties = propsBuilder.security().build();
            SkillProperties skillProperties = propsBuilder.skill().build();
            ToolProperties toolProperties = propsBuilder.tool().build();

            Clock clock = Clock.fixed(DEFAULT_NOW, ZoneOffset.UTC);
            McpTransportClient transportClient =
                    new McpTransportClient(
                            mcpProperties,
                            okHttpClient,
                            com.athena.mcp.client.McpSessionPoolProperties.defaults(),
                            securityProperties);
            ToggleableLocalSandboxClient sandboxClient =
                    new ToggleableLocalSandboxClient(
                            sandboxProperties,
                            skillProperties,
                            sandboxProperties.toolEnabled());

            try (AnnotationConfigApplicationContext appCtx =
                    new AnnotationConfigApplicationContext()) {
                appCtx.registerBean(DataSource.class, () -> ds);
                appCtx.registerBean(Clock.class, () -> clock);
                appCtx.registerBean(McpProperties.class, () -> mcpProperties);
                appCtx.registerBean(SandboxProperties.class, () -> sandboxProperties);
                appCtx.registerBean(SecurityProperties.class, () -> securityProperties);
                appCtx.registerBean(SkillProperties.class, () -> skillProperties);
                appCtx.registerBean(ToolProperties.class, () -> toolProperties);
                appCtx.registerBean(OkHttpClient.class, () -> okHttpClient);
                appCtx.registerBean(ObjectStorageService.class, () -> objectStorageService);
                appCtx.registerBean(McpTransportClient.class, () -> transportClient);
                appCtx.registerBean(SandboxExecutionClient.class, () -> sandboxClient);
                registerMapperBeans(appCtx, sqlSession);
                appCtx.register(FullToolSpringConfig.class);
                appCtx.refresh();

                FullToolContext ctx =
                        new FullToolContext(
                                ds,
                                jdbc,
                                clock,
                                appCtx.getBean(TransactionTemplate.class),
                                toolProperties,
                                sandboxProperties,
                                sandboxClient,
                                objectStorageService,
                                appCtx.getBean(AccessPolicyService.class),
                                appCtx.getBean(UserMapper.class),
                                appCtx.getBean(SessionMapper.class),
                                appCtx.getBean(SessionFileMapper.class),
                                appCtx.getBean(McpServerMapper.class),
                                appCtx.getBean(McpToolMapper.class),
                                appCtx.getBean(RunMapper.class),
                                appCtx.getBean(RunSnapshotMapper.class),
                                appCtx.getBean(SkillMapper.class),
                                appCtx.getBean(SkillVersionMapper.class),
                                appCtx.getBean(SubagentMapper.class),
                                appCtx.getBean(McpService.class),
                                transportClient,
                                appCtx.getBean(MemoryService.class),
                                appCtx.getBean(SessionFileService.class),
                                appCtx.getBean(SessionHistoryRecallService.class),
                                appCtx.getBean(SkillService.class),
                                appCtx.getBean(SkillScriptExecutor.class),
                                appCtx.getBean(SubagentService.class),
                                appCtx.getBean(SandboxToolExecutor.class),
                                appCtx.getBean(RunSnapshotService.class),
                                appCtx.getBean(RunEntityToolRunResolver.class),
                                appCtx.getBean(ToolApprovalFormatter.class),
                                appCtx.getBean(ToolArgumentsValidator.class),
                                appCtx.getBean(McpIdentityArgumentBinder.class),
                                appCtx.getBean(ToolRetryExecutor.class),
                                appCtx.getBean(BuiltinToolExecutor.class),
                                appCtx.getBean(AthenaToolExecutionBridge.class));
                action.run(ctx);
            }
        } finally {
            cleanupUploadedObjects(jdbc, objectStorageService);
            okHttpClient.dispatcher().executorService().shutdown();
            okHttpClient.connectionPool().evictAll();
            adminJdbc.execute("DROP SCHEMA IF EXISTS " + schema + " CASCADE");
        }
    }

    private static void registerMapperBeans(
            AnnotationConfigApplicationContext appCtx, SqlSessionTemplate sqlSession) {
        appCtx.registerBean(UserMapper.class, () -> sqlSession.getMapper(UserMapper.class));
        appCtx.registerBean(
                DepartmentMapper.class, () -> sqlSession.getMapper(DepartmentMapper.class));
        appCtx.registerBean(
                UserDepartmentMapper.class, () -> sqlSession.getMapper(UserDepartmentMapper.class));
        appCtx.registerBean(
                DeptAdminScopeMapper.class, () -> sqlSession.getMapper(DeptAdminScopeMapper.class));
        appCtx.registerBean(
                ResourceVisibilityGrantMapper.class,
                () -> sqlSession.getMapper(ResourceVisibilityGrantMapper.class));
        appCtx.registerBean(
                AuthSessionMapper.class, () -> sqlSession.getMapper(AuthSessionMapper.class));
        appCtx.registerBean(ProjectMapper.class, () -> sqlSession.getMapper(ProjectMapper.class));
        appCtx.registerBean(
                UserMemoryMapper.class, () -> sqlSession.getMapper(UserMemoryMapper.class));
        appCtx.registerBean(
                UserWorkProfileMapper.class,
                () -> sqlSession.getMapper(UserWorkProfileMapper.class));
        appCtx.registerBean(SessionMapper.class, () -> sqlSession.getMapper(SessionMapper.class));
        appCtx.registerBean(
                SessionFileMapper.class, () -> sqlSession.getMapper(SessionFileMapper.class));
        appCtx.registerBean(
                McpServerMapper.class, () -> sqlSession.getMapper(McpServerMapper.class));
        appCtx.registerBean(McpToolMapper.class, () -> sqlSession.getMapper(McpToolMapper.class));
        appCtx.registerBean(RunMapper.class, () -> sqlSession.getMapper(RunMapper.class));
        appCtx.registerBean(
                RunSnapshotMapper.class, () -> sqlSession.getMapper(RunSnapshotMapper.class));
        appCtx.registerBean(
                ConversationMessageMapper.class,
                () -> sqlSession.getMapper(ConversationMessageMapper.class));
        appCtx.registerBean(
                ExecutionMessageMapper.class,
                () -> sqlSession.getMapper(ExecutionMessageMapper.class));
        appCtx.registerBean(
                RunToolCallMapper.class, () -> sqlSession.getMapper(RunToolCallMapper.class));
        appCtx.registerBean(
                SessionContextEpisodeMapper.class,
                () -> sqlSession.getMapper(SessionContextEpisodeMapper.class));
        appCtx.registerBean(SkillMapper.class, () -> sqlSession.getMapper(SkillMapper.class));
        appCtx.registerBean(
                SkillVersionMapper.class, () -> sqlSession.getMapper(SkillVersionMapper.class));
        appCtx.registerBean(
                SkillExecutionMapper.class, () -> sqlSession.getMapper(SkillExecutionMapper.class));
        appCtx.registerBean(SubagentMapper.class, () -> sqlSession.getMapper(SubagentMapper.class));
        appCtx.registerBean(
                LlmModelProfileVersionMapper.class,
                () -> sqlSession.getMapper(LlmModelProfileVersionMapper.class));
    }

    public static MockMvc buildToolMockMvc(ToolGovernanceService governanceService) {
        ObjectMapper mapper =
                JacksonConfig.sharedJsonMapper()
                        .copy()
                        .setPropertyNamingStrategy(PropertyNamingStrategies.SNAKE_CASE)
                        .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
        return MockMvcBuilders.standaloneSetup(new ToolController(governanceService))
                .setControllerAdvice(new GlobalExceptionHandler())
                .setMessageConverters(new MappingJackson2HttpMessageConverter(mapper))
                .build();
    }

    public static AuthContext seedUserWithSession(
            JdbcTemplate jdbc,
            String userId,
            String sessionId,
            UserRole role,
            String employeeNo,
            Instant now) {
        return seedUserWithSession(
                jdbc, userId, sessionId, role, UserStatus.ACTIVE, employeeNo, now);
    }

    public static AuthContext seedUserWithSession(
            JdbcTemplate jdbc,
            String userId,
            String sessionId,
            UserRole role,
            UserStatus status,
            String employeeNo,
            Instant now) {
        Timestamp ts = Timestamp.from(now);
        jdbc.update(
                "INSERT INTO users (id, email, password_hash, display_name, employee_no, status,"
                        + " role, auth_provider, created_at, updated_at)"
                        + " VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)"
                        + " ON CONFLICT (id) DO NOTHING",
                userId,
                userId + "@corp.com",
                "argon2id_test_placeholder",
                "User " + userId,
                employeeNo,
                status.value(),
                role.value(),
                AuthProvider.LOCAL.value(),
                ts,
                ts);
        if (sessionId != null && !sessionId.isBlank()) {
            jdbc.update(
                    "INSERT INTO auth_sessions (id, user_id, token_sha256, expires_at, created_at)"
                            + " VALUES (?, ?, ?, ?, ?)"
                            + " ON CONFLICT (id) DO NOTHING",
                    sessionId,
                    userId,
                    "sha256_" + sessionId,
                    Timestamp.from(now.plusSeconds(3600)),
                    ts);
        }
        return new AuthContext(
                new AuthUser(
                        userId,
                        userId + "@corp.com",
                        "User " + userId,
                        status,
                        role,
                        AuthProvider.LOCAL,
                        null,
                        null,
                        now,
                        now),
                sessionId);
    }

    public static void seedDepartment(JdbcTemplate jdbc, String deptId, String name, Instant now) {
        Timestamp ts = Timestamp.from(now);
        jdbc.update(
                "INSERT INTO departments (id, external_id, parent_id, name, path, sort_order,"
                        + " status, created_at, updated_at)"
                        + " VALUES (?, ?, NULL, ?, ?, 0, ?, ?, ?)"
                        + " ON CONFLICT (id) DO NOTHING",
                deptId,
                "ext_" + deptId,
                name,
                "/" + deptId + "/",
                DepartmentStatus.ACTIVE.value(),
                ts,
                ts);
    }

    public static void seedUserDepartment(
            JdbcTemplate jdbc, String userId, String deptId, boolean primary) {
        jdbc.update(
                "INSERT INTO user_departments (user_id, department_id, primary_department)"
                        + " VALUES (?, ?, ?) ON CONFLICT DO NOTHING",
                userId,
                deptId,
                primary);
    }

    public static void seedDepartmentGrant(
            JdbcTemplate jdbc,
            String resourceType,
            String resourceId,
            String deptId,
            Instant now) {
        jdbc.update(
                "INSERT INTO resource_visibility_grants (id, resource_type, resource_id,"
                        + " target_type, target_id, include_subdepartments, created_at)"
                        + " VALUES (?, ?, ?, 'department', ?, true, ?)"
                        + " ON CONFLICT (resource_type, resource_id, target_type, target_id)"
                        + " DO NOTHING",
                "rvg_" + resourceId + "_" + deptId,
                resourceType,
                resourceId,
                deptId,
                Timestamp.from(now));
    }

    public static void seedProject(
            JdbcTemplate jdbc, String projectId, String ownerId, String name, Instant now) {
        Timestamp ts = Timestamp.from(now);
        jdbc.update(
                "INSERT INTO projects (id, owner_id, name, description, created_at, updated_at)"
                        + " VALUES (?, ?, ?, '', ?, ?) ON CONFLICT (id) DO NOTHING",
                projectId,
                ownerId,
                name,
                ts,
                ts);
    }

    public static void seedChatSession(
            JdbcTemplate jdbc, String sessionId, String ownerId, String projectId, Instant now) {
        Timestamp ts = Timestamp.from(now);
        jdbc.update(
                "INSERT INTO sessions (id, owner_id, project_id, title, created_at, updated_at)"
                        + " VALUES (?, ?, ?, 'Tool IT Session', ?, ?)"
                        + " ON CONFLICT (id) DO NOTHING",
                sessionId,
                ownerId,
                projectId,
                ts,
                ts);
    }

    public static void seedRunAndToolCall(
            JdbcTemplate jdbc,
            String userId,
            String sessionId,
            String runId,
            String toolCallId,
            Instant now) {
        Timestamp ts = Timestamp.from(now);
        String modelProfileId = "mp_tool_it";
        String triggerMsgId = "cmsg_" + runId;
        String callMsgId = "emsg_" + runId;
        TransactionTemplate tx =
                new TransactionTemplate(
                        new DataSourceTransactionManager(
                                Objects.requireNonNull(jdbc.getDataSource())));
        tx.executeWithoutResult(
                status -> {
                    jdbc.update(
                            "INSERT INTO sessions (id, owner_id, title, created_at, updated_at)"
                                    + " VALUES (?, ?, 'Tool IT Session', ?, ?)"
                                    + " ON CONFLICT (id) DO NOTHING",
                            sessionId,
                            userId,
                            ts,
                            ts);
                    jdbc.update(
                            "INSERT INTO llm_providers (id, name, driver_key, base_url,"
                                    + " api_key_ciphertext, api_key_nonce,"
                                    + " api_key_encryption_key_version, enabled, created_at,"
                                    + " updated_at)"
                                    + " VALUES ('llmprov_tool_it', 'Tool IT Provider', 'openai',"
                                    + " 'http://localhost', ?::bytea, ?::bytea, 1, true, ?, ?)"
                                    + " ON CONFLICT (id) DO NOTHING",
                            new byte[] {1},
                            new byte[] {1},
                            ts,
                            ts);
                    jdbc.update(
                            "INSERT INTO llm_model_profile_versions (id, provider_id, name,"
                                    + " protocol, base_url, model, context_window_tokens,"
                                    + " tokenizer_encoding, max_output_tokens,"
                                    + " request_timeout_seconds, execution_timeout_seconds,"
                                    + " max_concurrency, created_at, updated_at)"
                                    + " VALUES (?, 'llmprov_tool_it', 'Tool IT Model',"
                                    + " 'chat_completions', 'http://localhost', 'test-model',"
                                    + " 8192, 'cl100k_base', 2048, 30, 60, 4, ?, ?)"
                                    + " ON CONFLICT (id) DO NOTHING",
                            modelProfileId,
                            ts,
                            ts);
                    jdbc.update(
                            "INSERT INTO conversation_messages (id, session_id, role, status,"
                                    + " sequence, parts, run_id, context_turn_id, created_at,"
                                    + " metadata)"
                                    + " VALUES (?, ?, 'user', 'completed', 1, '[]'::jsonb, ?,"
                                    + " 'turn_1', ?, '{}'::jsonb)"
                                    + " ON CONFLICT (id) DO NOTHING",
                            triggerMsgId,
                            sessionId,
                            runId,
                            ts);
                    jdbc.update(
                            "INSERT INTO runs (id, session_id, owner_id, status,"
                                    + " trigger_message_id, context_cutoff_sequence,"
                                    + " model_profile_id, main_prompt_version_id,"
                                    + " queued_at, created_at,"
                                    + " updated_at)"
                                    + " VALUES (?, ?, ?, 'running', ?, 1, ?,"
                                    + " 'sysprompt_main_initial', ?, ?, ?)"
                                    + " ON CONFLICT (id) DO NOTHING",
                            runId,
                            sessionId,
                            userId,
                            triggerMsgId,
                            modelProfileId,
                            ts,
                            ts,
                            ts);
                    jdbc.update(
                            "INSERT INTO execution_messages (id, session_id, run_id, thread_id,"
                                    + " sequence, role, parts, created_at, metadata)"
                                    + " VALUES (?, ?, ?, ?, 1, 'assistant', '[]'::jsonb, ?,"
                                    + " '{}'::jsonb)"
                                    + " ON CONFLICT (id) DO NOTHING",
                            callMsgId,
                            sessionId,
                            runId,
                            runId,
                            ts);
                    if (toolCallId != null && !toolCallId.isBlank()) {
                        Integer nextOrdinal =
                                jdbc.queryForObject(
                                        "SELECT COALESCE(MAX(ordinal), 0) + 1 FROM run_tool_calls"
                                                + " WHERE run_id = ?",
                                        Integer.class,
                                        runId);
                        jdbc.update(
                                "INSERT INTO run_tool_calls (id, run_id, session_id,"
                                        + " protocol_tool_call_id, ordinal, tool_id, tool_kind,"
                                        + " function_name, execution_epoch, status, call_message_id)"
                                        + " VALUES (?, ?, ?, ?, ?, 'builtin_skill_execute',"
                                        + " 'builtin', 'skill_execute', 1, 'executing', ?)"
                                        + " ON CONFLICT (id) DO NOTHING",
                                toolCallId,
                                runId,
                                sessionId,
                                "proto_" + toolCallId,
                                nextOrdinal == null ? 1 : nextOrdinal,
                                callMsgId);
                    }
                });
    }

    /**
     * 构造真实运行于 /bin/sh 的最小 JSON-RPC 2.0 Stdio MCP 服务端，支持自定义 tools/call 结果 JSON。
     */
    public static List<String> stdioMcpCallArgs(String callResultJson) {
        String escaped = callResultJson.replace("'", "'\\''");
        String script =
                "while IFS= read -r line; do "
                        + "id=$(printf '%s' \"$line\" | sed -E 's/\"params\":\\{.*//' | sed -E -n 's/.*\"id\":([^,}]+).*/\\1/p'); "
                        + "case \"$line\" in "
                        + "*\\\"server/discover\\\"*) printf '{\"jsonrpc\":\"2.0\",\"id\":%s,\"error\":{\"code\":-32601,\"message\":\"Method not found\"}}\\n' \"$id\" ;; "
                        + "*\\\"initialize\\\"*) printf '{\"jsonrpc\":\"2.0\",\"id\":%s,\"result\":{\"protocolVersion\":\"2024-11-05\",\"capabilities\":{\"tools\":{}},\"serverInfo\":{\"name\":\"athena-tool-it\",\"version\":\"1.0\"}}}\\n' \"$id\" ;; "
                        + "*\\\"tools/call\\\"*) printf '{\"jsonrpc\":\"2.0\",\"id\":%s,\"result\":%s}\\n' \"$id\" '"
                        + escaped
                        + "' ;; "
                        + "esac; "
                        + "done";
        return List.of("-c", script);
    }

    /**
     * 构造将 tools/call 原始请求行落盘到指定文件再返回成功结果的真实 Stdio MCP 服务端，用于断言真实下发的入参。
     */
    public static List<String> stdioMcpCaptureCallArgs(String captureFilePath, String callResultJson) {
        String escapedResult = callResultJson.replace("'", "'\\''");
        String escapedPath = captureFilePath.replace("'", "'\\''");
        String script =
                "while IFS= read -r line; do "
                        + "id=$(printf '%s' \"$line\" | sed -E 's/\"params\":\\{.*//' | sed -E -n 's/.*\"id\":([^,}]+).*/\\1/p'); "
                        + "case \"$line\" in "
                        + "*\\\"server/discover\\\"*) printf '{\"jsonrpc\":\"2.0\",\"id\":%s,\"error\":{\"code\":-32601,\"message\":\"Method not found\"}}\\n' \"$id\" ;; "
                        + "*\\\"initialize\\\"*) printf '{\"jsonrpc\":\"2.0\",\"id\":%s,\"result\":{\"protocolVersion\":\"2024-11-05\",\"capabilities\":{\"tools\":{}},\"serverInfo\":{\"name\":\"athena-tool-it\",\"version\":\"1.0\"}}}\\n' \"$id\" ;; "
                        + "*\\\"tools/call\\\"*) printf '%s\\n' \"$line\" >> '"
                        + escapedPath
                        + "'; printf '{\"jsonrpc\":\"2.0\",\"id\":%s,\"result\":%s}\\n' \"$id\" '"
                        + escapedResult
                        + "' ;; "
                        + "esac; "
                        + "done";
        return List.of("-c", script);
    }

    /**
     * 构造前 N 次调用阻塞超限触发瞬态 mcp_tool_timeout、第 N+1 次返回成功的真实 Stdio MCP 服务端（用于重试测试）。
     */
    public static List<String> stdioMcpFlakyCallArgs(
            String counterFilePath, int failCount, String successResultJson) {
        String escapedPath = counterFilePath.replace("'", "'\\''");
        String escapedResult = successResultJson.replace("'", "'\\''");
        String script =
                "while IFS= read -r line; do "
                        + "id=$(printf '%s' \"$line\" | sed -E 's/\"params\":\\{.*//' | sed -E -n 's/.*\"id\":([^,}]+).*/\\1/p'); "
                        + "case \"$line\" in "
                        + "*\\\"server/discover\\\"*) printf '{\"jsonrpc\":\"2.0\",\"id\":%s,\"error\":{\"code\":-32601,\"message\":\"Method not found\"}}\\n' \"$id\" ;; "
                        + "*\\\"initialize\\\"*) printf '{\"jsonrpc\":\"2.0\",\"id\":%s,\"result\":{\"protocolVersion\":\"2024-11-05\",\"capabilities\":{\"tools\":{}},\"serverInfo\":{\"name\":\"athena-tool-it\",\"version\":\"1.0\"}}}\\n' \"$id\" ;; "
                        + "*\\\"tools/call\\\"*) "
                        + "c=0; [ -f '"
                        + escapedPath
                        + "' ] && c=$(cat '"
                        + escapedPath
                        + "'); "
                        + "c=$((c + 1)); printf '%s' \"$c\" > '"
                        + escapedPath
                        + "'; "
                        + "if [ \"$c\" -le "
                        + failCount
                        + " ]; then sleep 3; exit 0; fi; "
                        + "printf '{\"jsonrpc\":\"2.0\",\"id\":%s,\"result\":%s}\\n' \"$id\" '"
                        + escapedResult
                        + "' ;; "
                        + "esac; "
                        + "done";
        return List.of("-c", script);
    }

    public static byte[] buildZip(Map<String, String> entries) throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        try (ZipOutputStream zos = new ZipOutputStream(baos, StandardCharsets.UTF_8)) {
            for (Map.Entry<String, String> e : entries.entrySet()) {
                zos.putNextEntry(new ZipEntry(e.getKey()));
                if (!e.getKey().endsWith("/")) {
                    zos.write(e.getValue().getBytes(StandardCharsets.UTF_8));
                }
                zos.closeEntry();
            }
        }
        return baos.toByteArray();
    }

    public static SecretCipher testSecretCipher() {
        return new SecretCipher(TEST_SECRET_KEY, 1);
    }

    private record DbConnectionInfo(String url, String user, String password) {}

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

    private static SqlSessionTemplate createSqlSession(DataSource ds, List<Class<?>> mappers)
            throws Exception {
        MybatisConfiguration configuration = new MybatisConfiguration();
        configuration.setMapUnderscoreToCamelCase(true);
        configuration.setDefaultEnumTypeHandler(MybatisEnumTypeHandler.class);
        for (Class<?> mapper : mappers) {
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

    private static void cleanupUploadedObjects(
            JdbcTemplate jdbc, ObjectStorageService objectStorageService) {
        if (jdbc == null) {
            return;
        }
        for (String sql :
                List.of(
                        "SELECT object_key FROM skill_versions WHERE object_key IS NOT NULL",
                        "SELECT log_object_key FROM skill_executions WHERE log_object_key IS NOT NULL",
                        "SELECT object_key FROM session_files WHERE object_key IS NOT NULL")) {
            try {
                List<String> keys = jdbc.queryForList(sql, String.class);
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
            if (isPostgresRequired()) {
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
        List<PropertySource<?>> yamlSources =
                new YamlPropertySourceLoader()
                        .load("application.yml", new ClassPathResource("application.yml"));
        for (PropertySource<?> source : yamlSources) {
            env.getPropertySources().addLast(source);
        }
        StorageProperties storageProps =
                Binder.get(env).bind("athena.storage", StorageProperties.class).get();
        String endpoint = storageProps.endpoint().trim();
        String fullEndpoint =
                endpoint.startsWith("http://") || endpoint.startsWith("https://")
                        ? endpoint
                        : (storageProps.secure() ? "https://" : "http://") + endpoint;

        OkHttpClient probeHttp =
                new OkHttpClient.Builder()
                        .connectTimeout(Duration.ofSeconds(2))
                        .readTimeout(Duration.ofSeconds(5))
                        .writeTimeout(Duration.ofSeconds(5))
                        .build();
        try {
            MinioClient adminClient =
                    MinioClient.builder()
                            .endpoint(fullEndpoint)
                            .credentials(storageProps.accessKey(), storageProps.secretKey())
                            .httpClient(probeHttp)
                            .build();
            try {
                boolean exists =
                        adminClient.bucketExists(
                                BucketExistsArgs.builder().bucket(storageProps.bucket()).build());
                if (!exists) {
                    adminClient.makeBucket(
                            MakeBucketArgs.builder().bucket(storageProps.bucket()).build());
                }
                return storageProps;
            } catch (Exception e) {
                if (isMinioRequired()) {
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

    private static boolean isPostgresRequired() {
        return Boolean.parseBoolean(System.getProperty(REQUIRE_POSTGRES_PROPERTY))
                || "true".equalsIgnoreCase(System.getenv(REQUIRE_POSTGRES_ENV))
                || "true".equalsIgnoreCase(System.getenv("CI"));
    }

    private static boolean isMinioRequired() {
        return Boolean.parseBoolean(System.getProperty(REQUIRE_MINIO_PROPERTY))
                || "true".equalsIgnoreCase(System.getenv(REQUIRE_MINIO_ENV))
                || "true".equalsIgnoreCase(System.getenv("CI"));
    }
}
