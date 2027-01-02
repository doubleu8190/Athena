package com.athena.knowledge.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.athena.access.mapper.ResourceVisibilityGrantMapper;
import com.athena.access.service.AccessPolicyService;
import com.athena.common.execution.ExecutionControl;
import com.athena.config.TestProperties;
import com.athena.config.properties.EmbeddingProperties;
import com.athena.config.properties.GraphWorkerProperties;
import com.athena.config.properties.KnowledgeWorkerProperties;
import com.athena.config.properties.LlmProperties;
import com.athena.config.properties.McpProperties;
import com.athena.config.properties.OtlpTracingProperties;
import com.athena.config.properties.QdrantProperties;
import com.athena.config.properties.RerankProperties;
import com.athena.conversation.nodes.LlmNodeHandlerProvider;
import com.athena.graph.checkpoint.mapper.GraphDefinitionMapper;
import com.athena.graph.checkpoint.mapper.GraphVersionMapper;
import com.athena.graph.declarative.BuiltInGraphBootstrapService;
import com.athena.graph.declarative.CelExpressionEngine;
import com.athena.graph.declarative.GraphVersionResolver;
import com.athena.graph.nodes.DeclarativeNodeActionRegistry;
import com.athena.knowledge.client.QdrantClient;
import com.athena.knowledge.client.RemoteEmbeddingClient;
import com.athena.knowledge.client.RemoteRerankClient;
import com.athena.knowledge.mapper.KnowledgeBaseMapper;
import com.athena.knowledge.mapper.KnowledgeChunkMapper;
import com.athena.knowledge.mapper.KnowledgeDocumentMapper;
import com.athena.knowledge.mapper.KnowledgeJobMapper;
import com.athena.knowledge.mapper.ProjectKnowledgeBaseMapper;
import com.athena.knowledge.nodes.BuiltInRagGraphBootstrap;
import com.athena.knowledge.nodes.KnowledgeRerankNodeHandlerProvider;
import com.athena.knowledge.nodes.KnowledgeRetrieveNodeHandlerProvider;
import com.athena.knowledge.pipeline.ChineseTokenizer;
import com.athena.knowledge.service.KnowledgeSearchService;
import com.athena.knowledge.service.KnowledgeSearchService.AccessCheckMode;
import com.athena.knowledge.service.KnowledgeSearchService.RecallResult;
import com.athena.knowledge.service.KnowledgeService;
import com.athena.knowledge.service.RagGraphExecutionService;
import com.athena.llm.client.LlmClient;
import com.athena.llm.client.LlmCompleteResult;
import com.athena.llm.client.LlmFinishReason;
import com.athena.llm.client.LlmRequest;
import com.athena.llm.client.LlmStreamListener;
import com.athena.llm.client.LlmStreamResult;
import com.athena.llm.client.LlmUsage;
import com.athena.llm.client.TokenCounter;
import com.athena.llm.mapper.LlmCompressionPolicyVersionMapper;
import com.athena.llm.mapper.LlmCurrentCompressionPolicyMapper;
import com.athena.llm.mapper.LlmDefaultModelProfileMapper;
import com.athena.llm.mapper.LlmModelProfileVersionMapper;
import com.athena.llm.mapper.LlmProviderMapper;
import com.athena.llm.model.LlmModels.RuntimeModelProfile;
import com.athena.llm.provider.LlmProviderDriverRegistry;
import com.athena.llm.service.ModelProfileService;
import com.athena.org.mapper.DepartmentMapper;
import com.athena.org.mapper.DeptAdminScopeMapper;
import com.athena.org.mapper.UserDepartmentMapper;
import com.athena.org.mapper.UserMapper;
import com.athena.org.service.UserLookupService;
import com.athena.project.mapper.ProjectMapper;
import com.athena.project.service.ProjectService;
import com.athena.auth.mapper.AuthSessionMapper;
import com.athena.auth.service.SuperAdminSessionVerifier;
import com.athena.common.enums.SecretPurpose;
import com.athena.security.crypto.SecretCipher;
import com.athena.security.enums.AuthProvider;
import com.athena.security.enums.UserRole;
import com.athena.security.enums.UserStatus;
import com.athena.security.filter.AuthPrecheckFilter;
import com.athena.security.model.AuthContext;
import com.athena.security.model.AuthUser;
import com.athena.subagent.SubagentPostgresTestSupport;
import com.athena.tracing.OtlpTraceExporter;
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
import com.sun.net.httpserver.HttpServer;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

import okhttp3.OkHttpClient;

import org.apache.ibatis.session.SqlSessionFactory;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.beans.factory.config.YamlPropertiesFactoryBean;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.io.ClassPathResource;
import org.springframework.http.MediaType;
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Properties;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 管理员 RAG 评测端点端到端集成测试（真实 PostgreSQL 隔离 Schema + 真实内部 Service + 本地 HTTP 协议桩）。
 */
class AdminRagEvalEndToEndPgIntegrationTest {

    private static final Instant NOW = Instant.parse("2026-12-06T12:00:00Z");
    private static final String TEST_SECRET_KEY_B64 =
            Base64.getEncoder().encodeToString(new byte[32]);

    @Test
    void executesCorrectiveRagEndToEndAndExportsOtlpSpans() throws Exception {
        YamlPropertiesFactoryBean yaml = new YamlPropertiesFactoryBean();
        yaml.setResources(new ClassPathResource("application.yml"));
        Properties defaults = Objects.requireNonNull(yaml.getObject());
        StandardEnvironment env = new StandardEnvironment();
        String baseUrl = env.resolvePlaceholders(defaults.getProperty("spring.datasource.url"));
        String user = env.resolvePlaceholders(defaults.getProperty("spring.datasource.username"));
        String pass = env.resolvePlaceholders(defaults.getProperty("spring.datasource.password"));

        try (Connection conn = DriverManager.getConnection(baseUrl, user, pass)) {
            assertThat(conn.isValid(2)).isTrue();
        } catch (SQLException e) {
            Assumptions.assumeTrue(false, "PostgreSQL unavailable: " + e.getMessage());
            return;
        }

        String schema = "it_rag_e2e_" + UUID.randomUUID().toString().replace("-", "").substring(0, 10);
        JdbcTemplate adminJdbc = new JdbcTemplate(new DriverManagerDataSource(baseUrl, user, pass));
        adminJdbc.execute("CREATE SCHEMA " + schema);

        CountDownLatch otlpLatch = new CountDownLatch(1);
        AtomicReference<String> otlpPayload = new AtomicReference<>("");
        HttpServer otlpServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        otlpServer.createContext(
                "/api/public/otel/v1/traces",
                exchange -> {
                    otlpPayload.set(
                            new String(
                                    exchange.getRequestBody().readAllBytes(),
                                    StandardCharsets.UTF_8));
                    exchange.sendResponseHeaders(200, -1);
                    exchange.close();
                    otlpLatch.countDown();
                });
        otlpServer.start();

        HttpServer rerankServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        rerankServer.createContext(
                "/rerank",
                exchange -> {
                    byte[] body =
                            "{\"results\":[{\"index\":0,\"relevance_score\":2.0}]}"
                                    .getBytes(StandardCharsets.UTF_8);
                    exchange.getResponseHeaders().add("Content-Type", "application/json");
                    exchange.sendResponseHeaders(200, body.length);
                    exchange.getResponseBody().write(body);
                    exchange.close();
                });
        rerankServer.start();

        HttpServer embeddingServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        embeddingServer.createContext(
                "/v1/embeddings",
                exchange -> {
                    byte[] body =
                            "{\"data\":[{\"index\":0,\"embedding\":[0.1,0.2,0.3,0.4]}]}"
                                    .getBytes(StandardCharsets.UTF_8);
                    exchange.getResponseHeaders().add("Content-Type", "application/json");
                    exchange.sendResponseHeaders(200, body.length);
                    exchange.getResponseBody().write(body);
                    exchange.close();
                });
        embeddingServer.start();

        HttpServer qdrantServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        qdrantServer.createContext(
                "/collections/athena_knowledge_it/points/query",
                exchange -> {
                    byte[] body =
                            """
                            {
                              "result": {
                                "points": [
                                  {"id": "00000000-0000-0000-0000-000000000001", "score": 0.95, "payload": {"chunk_id": "chk_1"}},
                                  {"id": "00000000-0000-0000-0000-000000000002", "score": 0.80, "payload": {"chunk_id": "chk_2"}}
                                ]
                              },
                              "status": "ok"
                            }
                            """
                                    .getBytes(StandardCharsets.UTF_8);
                    exchange.getResponseHeaders().add("Content-Type", "application/json");
                    exchange.sendResponseHeaders(200, body.length);
                    exchange.getResponseBody().write(body);
                    exchange.close();
                });
        qdrantServer.start();

        OkHttpClient httpClient = new OkHttpClient();
        SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();
        StaticListableBeanFactory beanFactory = new StaticListableBeanFactory();
        beanFactory.addBean("objectMapper", new ObjectMapper());
        beanFactory.addBean("meterRegistry", meterRegistry);

        RemoteRerankClient rerankClient =
                new RemoteRerankClient(
                        new RerankProperties(
                                "http://127.0.0.1:" + rerankServer.getAddress().getPort(),
                                null,
                                "BAAI/bge-reranker-v2-m3",
                                32,
                                0.5,
                                RerankProperties.ScoreNormalization.SIGMOID,
                                3.0,
                                0),
                        httpClient,
                        beanFactory.getBeanProvider(MeterRegistry.class));
        EmbeddingProperties embeddingProperties =
                new EmbeddingProperties(
                        "http://127.0.0.1:" + embeddingServer.getAddress().getPort() + "/v1",
                        "emb-key",
                        "BAAI/bge-m3",
                        4,
                        false,
                        5.0,
                        16);
        RemoteEmbeddingClient embeddingClient =
                new RemoteEmbeddingClient(embeddingProperties, httpClient);
        QdrantClient qdrantClient =
                new QdrantClient(
                        new QdrantProperties(
                                "http://127.0.0.1:" + qdrantServer.getAddress().getPort(),
                                "",
                                "athena_knowledge_it",
                                "athena_memories_it",
                                "athena_graph_store_it",
                                5),
                        embeddingProperties,
                        httpClient);
        TokenCounter tokenCounter = new TokenCounter();

        try {
            String sep = baseUrl.contains("?") ? "&" : "?";
            DriverManagerDataSource ds =
                    new DriverManagerDataSource(
                            baseUrl + sep + "currentSchema=" + schema + ",public", user, pass);
            JdbcTemplate jdbc = new JdbcTemplate(ds);
            Flyway.configure()
                    .dataSource(ds)
                    .schemas(schema)
                    .defaultSchema(schema)
                    .locations("classpath:db/migration")
                    .load()
                    .migrate();

            MybatisConfiguration configuration = new MybatisConfiguration();
            configuration.setMapUnderscoreToCamelCase(true);
            configuration.setDefaultEnumTypeHandler(MybatisEnumTypeHandler.class);
            configuration.addMapper(KnowledgeBaseMapper.class);
            configuration.addMapper(KnowledgeDocumentMapper.class);
            configuration.addMapper(KnowledgeJobMapper.class);
            configuration.addMapper(KnowledgeChunkMapper.class);
            configuration.addMapper(ProjectKnowledgeBaseMapper.class);
            configuration.addMapper(ProjectMapper.class);
            configuration.addMapper(UserMapper.class);
            configuration.addMapper(DepartmentMapper.class);
            configuration.addMapper(UserDepartmentMapper.class);
            configuration.addMapper(DeptAdminScopeMapper.class);
            configuration.addMapper(ResourceVisibilityGrantMapper.class);
            configuration.addMapper(AuthSessionMapper.class);
            configuration.addMapper(GraphVersionMapper.class);
            configuration.addMapper(GraphDefinitionMapper.class);
            configuration.addMapper(LlmProviderMapper.class);
            configuration.addMapper(LlmModelProfileVersionMapper.class);
            configuration.addMapper(LlmDefaultModelProfileMapper.class);
            configuration.addMapper(LlmCompressionPolicyVersionMapper.class);
            configuration.addMapper(LlmCurrentCompressionPolicyMapper.class);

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
            SqlSessionTemplate sqlSession = new SqlSessionTemplate(factory);

            KnowledgeBaseMapper baseMapper = sqlSession.getMapper(KnowledgeBaseMapper.class);
            KnowledgeDocumentMapper documentMapper =
                    sqlSession.getMapper(KnowledgeDocumentMapper.class);
            KnowledgeJobMapper jobMapper = sqlSession.getMapper(KnowledgeJobMapper.class);
            KnowledgeChunkMapper chunkMapper = sqlSession.getMapper(KnowledgeChunkMapper.class);
            ProjectKnowledgeBaseMapper projectKnowledgeMapper =
                    sqlSession.getMapper(ProjectKnowledgeBaseMapper.class);
            GraphVersionMapper graphVersionMapper = sqlSession.getMapper(GraphVersionMapper.class);
            GraphDefinitionMapper graphDefinitionMapper =
                    sqlSession.getMapper(GraphDefinitionMapper.class);

            Clock clock = Clock.fixed(NOW, java.time.ZoneOffset.UTC);
            UserLookupService userLookupService =
                    new UserLookupService(sqlSession.getMapper(UserMapper.class));
            AccessPolicyService accessPolicyService =
                    new AccessPolicyService(
                            userLookupService,
                            sqlSession.getMapper(DepartmentMapper.class),
                            sqlSession.getMapper(UserDepartmentMapper.class),
                            sqlSession.getMapper(DeptAdminScopeMapper.class),
                            sqlSession.getMapper(ResourceVisibilityGrantMapper.class),
                            clock);
            ProjectService projectService =
                    new ProjectService(
                            sqlSession.getMapper(ProjectMapper.class), null, clock, null, null);
            KnowledgeService knowledgeService =
                    new KnowledgeService(
                            baseMapper,
                            documentMapper,
                            jobMapper,
                            projectKnowledgeMapper,
                            accessPolicyService,
                            projectService,
                            clock);
            KnowledgeSearchService searchService =
                    new KnowledgeSearchService(
                            knowledgeService,
                            baseMapper,
                            chunkMapper,
                            new ChineseTokenizer(),
                            embeddingClient,
                            tokenCounter,
                            KnowledgeWorkerProperties.defaults(),
                            rerankClient,
                            qdrantClient,
                            null);

            McpProperties mcpProperties = TestProperties.mcp().secretKey(TEST_SECRET_KEY_B64).build();
            SecretCipher cipher = SecretCipher.initCipher(mcpProperties);
            SecretCipher.SealedSecrets encryptedKey =
                    cipher.seal(
                            "prov_1",
                            SecretPurpose.LLM_PROVIDER_API_KEY,
                            Map.of("api_key", "test-api-key"));

            SubagentPostgresTestSupport.seedUser(
                    jdbc, "usr_admin", "admin@athena.local", UserRole.SUPER_ADMIN, NOW);
            jdbc.update(
                    """
                    INSERT INTO auth_sessions(id, user_id, token_sha256, expires_at, created_at)
                    VALUES ('sess_e2e', 'usr_admin', 'tok_e2e_sha256', ?, ?)
                    """,
                    Timestamp.from(NOW.plus(Duration.ofDays(1))),
                    Timestamp.from(NOW));
            SubagentPostgresTestSupport.seedUser(
                    jdbc, "usr_other", "other@athena.local", UserRole.MEMBER, NOW);
            jdbc.update(
                    """
                    INSERT INTO llm_providers(
                        id, name, driver_key, base_url, api_key_ciphertext, api_key_nonce,
                        api_key_encryption_key_version, enabled, version, created_at, updated_at
                    ) VALUES ('prov_1', 'Test Provider', 'openai_compatible', 'http://localhost', ?, ?, ?, true, 1, ?, ?)
                    """,
                    encryptedKey.ciphertext(),
                    encryptedKey.nonce(),
                    encryptedKey.keyVersion(),
                    Timestamp.from(NOW),
                    Timestamp.from(NOW));
            jdbc.update(
                    """
                    INSERT INTO llm_model_profile_versions(
                        id, name, protocol, base_url, model, context_window_tokens, tokenizer_encoding,
                        supports_stream, supports_tools, supports_parallel_tool_calls, max_output_tokens,
                        request_timeout_seconds, execution_timeout_seconds, max_concurrency, enabled,
                        visible_to_users, supports_vision, version, created_at, updated_at, provider_id,
                        sync_source, sync_status
                    ) VALUES (
                        'prof_default', 'Default', 'chat_completions', 'http://localhost', 'gpt',
                        128000, 'cl100k_base', true, true, false, 4096, 30, 60, 4, true, true,
                        false, 1, ?, ?, 'prov_1', 'manual', 'active'
                    )
                    """,
                    Timestamp.from(NOW),
                    Timestamp.from(NOW));
            jdbc.update(
                    """
                    INSERT INTO llm_default_model_profile(singleton_id, model_profile_id)
                    VALUES (1, 'prof_default')
                    """);

            jdbc.update(
                    """
                    INSERT INTO knowledge_bases(id, owner_id, name, visibility_scope, created_at, updated_at)
                    VALUES ('kb_1', 'usr_admin', '报销库', 'personal', ?, ?)
                    """,
                    Timestamp.from(NOW),
                    Timestamp.from(NOW));
            jdbc.update(
                    """
                    INSERT INTO knowledge_documents(id, owner_id, knowledge_base_id, title, created_at, updated_at)
                    VALUES ('doc_1', 'usr_admin', 'kb_1', '差旅规范', ?, ?)
                    """,
                    Timestamp.from(NOW),
                    Timestamp.from(NOW));
            jdbc.update(
                    """
                    INSERT INTO knowledge_document_versions(
                        id, document_id, owner_id, source_text, content_sha256,
                        embedding_profile_id, status, warnings, chunk_count, created_at, completed_at
                    ) VALUES ('ver_1', 'doc_1', 'usr_admin', '住宿上限 600 元；餐补 100 元', 'sha_1', ?, 'ready', '[]'::jsonb, 2, ?, ?)
                    """,
                    embeddingClient.profileId(),
                    Timestamp.from(NOW),
                    Timestamp.from(NOW));
            jdbc.update(
                    "UPDATE knowledge_documents SET active_version_id = 'ver_1' WHERE id = 'doc_1'");
            jdbc.update(
                    """
                    INSERT INTO knowledge_chunks(id, document_id, version_id, ordinal, content, locator, token_count)
                    VALUES ('chk_1', 'doc_1', 'ver_1', 0, '住宿上限 600 元', '{"kind":"text"}'::jsonb, 10),
                           ('chk_2', 'doc_1', 'ver_1', 1, '餐补 100 元', '{"kind":"text"}'::jsonb, 8)
                    """);

            // 验证真实 KnowledgeSearchService.resolveSearchableBaseIds 与 retrieveCandidates
            assertThat(searchService.resolveSearchableBaseIds("usr_admin", null, List.of("kb_1")))
                    .contains(List.of("kb_1"));
            RecallResult preverified =
                    searchService.retrieveCandidates(
                            "usr_admin",
                            List.of("kb_1"),
                            "差旅住宿标准",
                            1,
                            AccessCheckMode.PREVERIFIED_BASE_IDS);
            assertThat(preverified.hits()).hasSize(1);
            assertThat(preverified.hits().getFirst().chunkId()).isEqualTo("chk_1");
            assertThat(preverified.channels()).contains("keyword", "semantic");

            org.assertj.core.api.Assertions.assertThatThrownBy(
                            () ->
                                    searchService.retrieveCandidates(
                                            "usr_other",
                                            List.of("kb_1"),
                                            "差旅住宿标准",
                                            5,
                                            AccessCheckMode.VERIFY_READABLE))
                    .isInstanceOf(com.athena.web.DomainException.class)
                    .extracting("code")
                    .isEqualTo("knowledge_base_not_found");

            KnowledgeRetrieveNodeHandlerProvider retrieveProvider =
                    new KnowledgeRetrieveNodeHandlerProvider(
                            searchService,
                            TestProperties.ragExecution(),
                            beanFactory.getBeanProvider(MeterRegistry.class));
            KnowledgeRerankNodeHandlerProvider rerankProvider =
                    new KnowledgeRerankNodeHandlerProvider(
                            searchService,
                            TestProperties.ragExecution(),
                            beanFactory.getBeanProvider(MeterRegistry.class));
            DeclarativeNodeActionRegistry actionRegistry =
                    new DeclarativeNodeActionRegistry(
                            List.of(
                                    new LlmNodeHandlerProvider(),
                                    retrieveProvider,
                                    rerankProvider));

            BuiltInGraphBootstrapService bootstrapService =
                    new BuiltInGraphBootstrapService(graphDefinitionMapper, graphVersionMapper);
            bootstrapService.ensureBuiltInDeclarativeGraph(
                    new BuiltInGraphBootstrapService.BuiltInDeclarativeGraphSpec(
                            BuiltInRagGraphBootstrap.RAG_GRAPH_ID,
                            BuiltInRagGraphBootstrap.RAG_GRAPH_SLUG,
                            "Corrective RAG 默认检索图",
                            "e2e",
                            BuiltInRagGraphBootstrap.RAG_GRAPH_VERSION_ID,
                            BuiltInRagGraphBootstrap.defaultCorrectiveRagSpec(
                                    TestProperties.ragExecution()),
                            "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef",
                            "v1",
                            Map.of()));
            GraphVersionResolver graphVersionResolver =
                    new GraphVersionResolver(
                            graphVersionMapper, new CelExpressionEngine(), actionRegistry);

            AtomicInteger llmStep = new AtomicInteger(0);
            LlmClient scriptedLlmClient =
                    new LlmClient() {
                        @Override
                        public Duration getCancelPollInterval() {
                            return Duration.ofMillis(50);
                        }

                        @Override
                        public LlmCompleteResult complete(
                                RuntimeModelProfile runtime, LlmRequest request) {
                            throw new UnsupportedOperationException("unused");
                        }

                        @Override
                        public LlmStreamResult stream(
                                RuntimeModelProfile runtime,
                                LlmRequest request,
                                LlmStreamListener listener,
                                ExecutionControl control) {
                            String json =
                                    switch (llmStep.getAndIncrement()) {
                                        case 0 -> "{\"queries\":[\"差旅住宿标准\"]}";
                                        case 1 ->
                                                "{\"sufficiency\":\"SUFFICIENT\",\"missing_aspects\":[],\"retry_guidance\":\"\"}";
                                        default ->
                                                "{\"answer\":\"住宿上限为 600 元 [1]。\",\"sufficiency\":\"SUFFICIENT\",\"citations\":[{\"index\":1,\"chunk_id\":\"chk_1\",\"document_id\":\"doc_1\",\"excerpt\":\"住宿上限 600 元\"}],\"diagnostics\":{}}";
                                    };
                            return new LlmStreamResult(
                                    json,
                                    "",
                                    List.of(),
                                    LlmFinishReason.STOP,
                                    new LlmUsage(10, 5, 0));
                        }
                    };

            ModelProfileService modelProfileService =
                    new ModelProfileService(
                            sqlSession.getMapper(LlmModelProfileVersionMapper.class),
                            sqlSession.getMapper(LlmProviderMapper.class),
                            new LlmProviderDriverRegistry(List.of()),
                            sqlSession.getMapper(LlmDefaultModelProfileMapper.class),
                            sqlSession.getMapper(LlmCompressionPolicyVersionMapper.class),
                            sqlSession.getMapper(LlmCurrentCompressionPolicyMapper.class),
                            new SuperAdminSessionVerifier(
                                    sqlSession.getMapper(AuthSessionMapper.class),
                                    userLookupService,
                                    clock),
                            mcpProperties,
                            LlmProperties.defaults(),
                            clock);

            String otlpEndpoint =
                    "http://127.0.0.1:"
                            + otlpServer.getAddress().getPort()
                            + "/api/public/otel/v1/traces";
            try (OtlpTraceExporter exporter =
                    new OtlpTraceExporter(
                            new OtlpTracingProperties(
                                    true, otlpEndpoint, null, "athena-backend", 3000, 8),
                            beanFactory.getBeanProvider(ObjectMapper.class),
                            beanFactory.getBeanProvider(MeterRegistry.class))) {
                RagGraphExecutionService execService =
                        new RagGraphExecutionService(
                                graphVersionResolver,
                                searchService,
                                chunkMapper,
                                scriptedLlmClient,
                                modelProfileService,
                                exporter,
                                GraphWorkerProperties.defaults(),
                                TestProperties.ragExecution(),
                                beanFactory.getBeanProvider(MeterRegistry.class));
                try {
                    ObjectMapper mvcMapper =
                            new ObjectMapper()
                                    .setPropertyNamingStrategy(PropertyNamingStrategies.SNAKE_CASE)
                                    .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
                    MockMvc mvc =
                            MockMvcBuilders.standaloneSetup(new AdminRagEvalController(execService))
                                    .setControllerAdvice(new GlobalExceptionHandler())
                                    .setMessageConverters(
                                            new MappingJackson2HttpMessageConverter(mvcMapper))
                                    .build();

                    AuthContext admin =
                            new AuthContext(
                                    new AuthUser(
                                            "usr_admin",
                                            "admin@athena.local",
                                            "Admin",
                                            UserStatus.ACTIVE,
                                            UserRole.SUPER_ADMIN,
                                            AuthProvider.LOCAL,
                                            null,
                                            null,
                                            NOW,
                                            NOW),
                                    "sess_e2e");

                    // 验证 graph_slug 与 graph_version_id 不匹配时返回 422
                    mvc.perform(
                                    post("/api/v1/admin/graphs/rag/execute")
                                            .requestAttr(
                                                    AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, admin)
                                            .contentType(MediaType.APPLICATION_JSON)
                                            .content(
                                                    """
                                                    {
                                                      "user_query": "差旅住宿标准",
                                                      "graph_slug": "other_graph_slug",
                                                      "graph_version_id": "%s"
                                                    }
                                                    """
                                                            .formatted(
                                                                    BuiltInRagGraphBootstrap
                                                                            .RAG_GRAPH_VERSION_ID)))
                            .andExpect(status().isUnprocessableEntity())
                            .andExpect(jsonPath("$.detail").value("rag_graph_ref_mismatch"));

                    String traceId = "4bf92f3577b34da6a3ce929d0e0e4736";
                    String traceparent = "00-" + traceId + "-00f067aa0ba902b7-01";

                    String responseBody =
                            mvc.perform(
                                            post("/api/v1/admin/graphs/rag/execute")
                                                    .requestAttr(
                                                            AuthPrecheckFilter
                                                                    .PRE_AUTH_CONTEXT_ATTR,
                                                            admin)
                                                    .header("traceparent", traceparent)
                                                    .contentType(MediaType.APPLICATION_JSON)
                                                    .content(
                                                            "{\"user_query\":\"差旅住宿标准\",\"knowledge_base_ids\":[\"kb_1\"]}"))
                                    .andExpect(status().isOk())
                                    .andExpect(jsonPath("$.status").value("COMPLETED"))
                                    .andExpect(jsonPath("$.trace_id").value(traceId))
                                    .andExpect(
                                            jsonPath("$.graph_version_id")
                                                    .value(
                                                            BuiltInRagGraphBootstrap
                                                                    .RAG_GRAPH_VERSION_ID))
                                    .andExpect(jsonPath("$.corpus_fingerprint").isNotEmpty())
                                    .andExpect(
                                            jsonPath("$.final_output.sufficiency")
                                                    .value("SUFFICIENT"))
                                    .andExpect(jsonPath("$.rag_trace.step_metrics").isArray())
                                    .andReturn()
                                    .getResponse()
                                    .getContentAsString(StandardCharsets.UTF_8);
                    Object rawCandidates =
                            mvcMapper
                                    .readTree(responseBody)
                                    .path("rag_trace")
                                    .path("raw_candidates");
                    assertThat(rawCandidates.toString()).doesNotContain("住宿上限 600 元");
                    var retrieveTimer =
                            meterRegistry
                                    .find("athena.knowledge.retrieve.duration")
                                    .tag("outcome", "success")
                                    .timer();
                    assertThat(retrieveTimer).isNotNull();
                    assertThat(retrieveTimer.count()).isGreaterThanOrEqualTo(1L);

                    assertThat(otlpLatch.await(5, TimeUnit.SECONDS)).isTrue();
                    assertThat(otlpPayload.get())
                            .contains("rag_graph.execute")
                            .contains(traceId)
                            .contains("query_rewrite")
                            .contains("retrieve_hybrid")
                            .contains("rerank_and_pack")
                            .contains("grade_evidence")
                            .contains("synthesize_answer");
                } finally {
                    execService.shutdown();
                    retrieveProvider.shutdown();
                }
            }
        } finally {
            otlpServer.stop(0);
            rerankServer.stop(0);
            embeddingServer.stop(0);
            qdrantServer.stop(0);
            httpClient.dispatcher().executorService().shutdown();
            httpClient.connectionPool().evictAll();
            adminJdbc.execute("DROP SCHEMA IF EXISTS " + schema + " CASCADE");
        }
    }
}
