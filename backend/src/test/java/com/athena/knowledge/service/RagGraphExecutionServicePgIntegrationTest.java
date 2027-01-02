package com.athena.knowledge.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.athena.config.TestProperties;
import com.athena.config.properties.GraphWorkerProperties;
import com.athena.config.properties.KnowledgeWorkerProperties;
import com.athena.config.properties.LlmProperties;
import com.athena.config.properties.McpProperties;
import com.athena.config.properties.OtlpTracingProperties;
import com.athena.graph.checkpoint.mapper.GraphDefinitionMapper;
import com.athena.graph.checkpoint.mapper.GraphVersionMapper;
import com.athena.graph.core.CompiledGraph;
import com.athena.graph.declarative.BuiltInGraphBootstrapService;
import com.athena.graph.declarative.CelExpressionEngine;
import com.athena.graph.declarative.GraphVersionResolver;
import com.athena.graph.nodes.DeclarativeNodeActionRegistry;
import com.athena.knowledge.mapper.KnowledgeChunkMapper;
import com.athena.knowledge.nodes.BuiltInRagGraphBootstrap;
import com.athena.knowledge.service.RagGraphModels.RagExecuteRequest;
import com.athena.llm.enums.LlmProtocol;
import com.athena.llm.enums.TokenizerEncoding;
import com.athena.llm.model.LlmModels.ModelProfileListResponse;
import com.athena.llm.model.LlmModels.RuntimeModelProfile;
import com.athena.llm.service.ModelProfileService;
import com.athena.security.enums.AuthProvider;
import com.athena.security.enums.UserRole;
import com.athena.security.enums.UserStatus;
import com.athena.security.model.AuthContext;
import com.athena.security.model.AuthUser;
import com.athena.subagent.SubagentPostgresTestSupport;
import com.athena.llm.client.TokenCounter;
import com.athena.tracing.OtlpTraceExporter;
import com.athena.web.DomainException;
import com.baomidou.mybatisplus.annotation.DbType;
import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.config.GlobalConfig;
import com.baomidou.mybatisplus.core.handlers.MybatisEnumTypeHandler;
import com.baomidou.mybatisplus.extension.plugins.MybatisPlusInterceptor;
import com.baomidou.mybatisplus.extension.plugins.inner.PaginationInnerInterceptor;
import com.baomidou.mybatisplus.extension.spring.MybatisSqlSessionFactoryBean;
import com.fasterxml.jackson.databind.ObjectMapper;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

import org.apache.ibatis.session.SqlSessionFactory;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.beans.factory.config.YamlPropertiesFactoryBean;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.io.ClassPathResource;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Properties;
import java.util.UUID;

class RagGraphExecutionServicePgIntegrationTest {

    private static final Instant NOW = Instant.parse("2026-12-20T08:00:00Z");

    @Test
    void validatesRetrievalOptionsAndAcceptsNegativeScoreThresholdForNoneNormalization() {
        // 合法选项（含负值 score_threshold 以兼容 ScoreNormalization.NONE）
        RagGraphPreparationSupport.validateRetrievalOptions(
                new RagGraphModels.RagRetrievalOptions(6, true, -0.5, 2000));
        assertThatThrownBy(
                        () ->
                                RagGraphPreparationSupport.validateRetrievalOptions(
                                        new RagGraphModels.RagRetrievalOptions(
                                                999, null, null, null)))
                .isInstanceOf(DomainException.class)
                .satisfies(
                        ex ->
                                assertThat(((DomainException) ex).getCode())
                                        .isEqualTo("retrieval_options_invalid"));
        assertThatThrownBy(
                        () ->
                                RagGraphPreparationSupport.validateRetrievalOptions(
                                        new RagGraphModels.RagRetrievalOptions(
                                                null, null, Double.NaN, null)))
                .isInstanceOf(DomainException.class)
                .satisfies(
                        ex ->
                                assertThat(((DomainException) ex).getCode())
                                        .isEqualTo("retrieval_options_invalid"));
        assertThatThrownBy(
                        () ->
                                RagGraphPreparationSupport.validateRetrievalOptions(
                                        new RagGraphModels.RagRetrievalOptions(
                                                null, null, null, 10)))
                .isInstanceOf(DomainException.class)
                .satisfies(
                        ex ->
                                assertThat(((DomainException) ex).getCode())
                                        .isEqualTo("retrieval_options_invalid"));
    }

    @Test
    void computesDeterministicAndChangeSensitiveFingerprintAndResolvesGraphAndModelViaPostgres()
            throws Exception {
        withIsolatedSchema(
                "rag_exec_pg",
                (jdbc, chunkMapper, graphVersionMapper, graphDefinitionMapper) -> {
                    BuiltInGraphBootstrapService bootstrapService =
                            new BuiltInGraphBootstrapService(
                                    graphDefinitionMapper, graphVersionMapper);
                    GraphVersionResolver graphVersionResolver =
                            new GraphVersionResolver(
                                    graphVersionMapper,
                                    new CelExpressionEngine(),
                                    new DeclarativeNodeActionRegistry(List.of()));
                    // 只写入图定义与版本，跳过无关子智能体表依赖
                    new BuiltInRagGraphBootstrap(
                            bootstrapService, null, TestProperties.ragExecution()) {
                        @Override
                        public void syncBuiltInRagGraphAndSubagent() {
                            bootstrapService.ensureBuiltInDeclarativeGraph(
                                    new BuiltInGraphBootstrapService.BuiltInDeclarativeGraphSpec(
                                            BuiltInRagGraphBootstrap.RAG_GRAPH_ID,
                                            BuiltInRagGraphBootstrap.RAG_GRAPH_SLUG,
                                            "Corrective RAG 默认检索图",
                                            "test",
                                            BuiltInRagGraphBootstrap.RAG_GRAPH_VERSION_ID,
                                            BuiltInRagGraphBootstrap.defaultCorrectiveRagSpec(TestProperties.ragExecution()),
                                            "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef",
                                            "v1",
                                            java.util.Map.of()));
                        }
                    }.syncBuiltInRagGraphAndSubagent();

                    SubagentPostgresTestSupport.seedUser(
                            jdbc, "usr_admin", "admin@athena.local", UserRole.SUPER_ADMIN, NOW);
                    jdbc.update(
                            """
                            INSERT INTO knowledge_bases(id, owner_id, name, visibility_scope, created_at, updated_at)
                            VALUES (?, ?, ?, 'personal', ?, ?)
                            """,
                            "kb_1",
                            "usr_admin",
                            "测试知识库",
                            Timestamp.from(NOW),
                            Timestamp.from(NOW));
                    jdbc.update(
                            """
                            INSERT INTO knowledge_documents(id, owner_id, knowledge_base_id, title, created_at, updated_at)
                            VALUES (?, ?, ?, ?, ?, ?)
                            """,
                            "doc_1",
                            "usr_admin",
                            "kb_1",
                            "报销制度",
                            Timestamp.from(NOW),
                            Timestamp.from(NOW));
                    jdbc.update(
                            """
                            INSERT INTO knowledge_document_versions(
                                id, document_id, owner_id, source_text, content_sha256,
                                embedding_profile_id, status, warnings, chunk_count, created_at, completed_at
                            ) VALUES (?, ?, ?, ?, ?, ?, 'ready', '[]'::jsonb, 1, ?, ?)
                            """,
                            "ver_1",
                            "doc_1",
                            "usr_admin",
                            "报销制度正文 v1",
                            "sha_v1",
                            "emb_profile_a",
                            Timestamp.from(NOW),
                            Timestamp.from(NOW));
                    jdbc.update(
                            "UPDATE knowledge_documents SET active_version_id = ? WHERE id = ?",
                            "ver_1",
                            "doc_1");

                    KnowledgeSearchService searchService =
                            new KnowledgeSearchService(
                                    null,
                                    null,
                                    null,
                                    null,
                                    null,
                                    new TokenCounter(),
                                    KnowledgeWorkerProperties.defaults(),
                                    null,
                                    null,
                                    null) {
                                @Override
                                public Optional<List<String>> resolveSearchableBaseIds(
                                        String ownerId,
                                        String projectId,
                                        List<String> requestedBaseIds) {
                                    return Optional.of(List.of("kb_1"));
                                }
                            };

                    ModelProfileService defaultModelService =
                            new ModelProfileService(
                                    null,
                                    null,
                                    null,
                                    null,
                                    null,
                                    null,
                                    null,
                                    (McpProperties) null,
                                    LlmProperties.defaults(),
                                    Clock.systemUTC()) {
                                @Override
                                public ModelProfileListResponse listWithDefault(
                                        AuthContext actor, String providerId, Boolean enabled) {
                                    return new ModelProfileListResponse(List.of(), "prof_default");
                                }

                                @Override
                                public RuntimeModelProfile resolveRuntimeCredentials(
                                        String profileId) {
                                    return new RuntimeModelProfile(
                                            profileId,
                                            "default",
                                            "prov_1",
                                            LlmProtocol.CHAT_COMPLETIONS,
                                            "http://localhost",
                                            "key",
                                            "gpt",
                                            "gpt",
                                            128000,
                                            TokenizerEncoding.CL100K_BASE,
                                            false,
                                            true,
                                            false,
                                            4096,
                                            30,
                                            1,
                                            60,
                                            null,
                                            null,
                                            false,
                                            1);
                                }
                            };

                    RagGraphPreparationSupport support =
                            new RagGraphPreparationSupport(
                                    graphVersionResolver,
                                    searchService,
                                    chunkMapper,
                                    defaultModelService);

                    RagExecuteRequest versionReq =
                            new RagExecuteRequest(
                                    null,
                                    BuiltInRagGraphBootstrap.RAG_GRAPH_VERSION_ID,
                                    "报销标准是什么",
                                    List.of("kb_1"),
                                    null,
                                    null,
                                    null,
                                    false);
                    CompiledGraph resolvedByVersion = support.resolveGraph(versionReq);
                    assertThat(resolvedByVersion.graphVersionId())
                            .isEqualTo(BuiltInRagGraphBootstrap.RAG_GRAPH_VERSION_ID);

                    AuthContext actor =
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
                                    "sess_1");
                    assertThat(support.resolveAndValidateModelProfileId(actor, null))
                            .isEqualTo("prof_default");

                    String fp1 = support.computeCorpusFingerprint("usr_admin", null, List.of("kb_1"));
                    String fp2 = support.computeCorpusFingerprint("usr_admin", null, List.of("kb_1"));
                    assertThat(fp1).isEqualTo(fp2);

                    jdbc.update(
                            """
                            UPDATE knowledge_document_versions
                            SET embedding_profile_id = 'emb_profile_b'
                            WHERE id = 'ver_1'
                            """);
                    String fpAfterEmbeddingChange =
                            support.computeCorpusFingerprint("usr_admin", null, List.of("kb_1"));
                    assertThat(fpAfterEmbeddingChange).isNotEqualTo(fp1);

                    // 验证无默认模型时返回 422 model_profile_id_required
                    ModelProfileService emptyDefaultModelService =
                            new ModelProfileService(
                                    null,
                                    null,
                                    null,
                                    null,
                                    null,
                                    null,
                                    null,
                                    (McpProperties) null,
                                    LlmProperties.defaults(),
                                    Clock.systemUTC()) {
                                @Override
                                public ModelProfileListResponse listWithDefault(
                                        AuthContext a, String providerId, Boolean enabled) {
                                    return new ModelProfileListResponse(List.of(), null);
                                }
                            };
                    RagGraphPreparationSupport noDefaultSupport =
                            new RagGraphPreparationSupport(
                                    graphVersionResolver,
                                    searchService,
                                    chunkMapper,
                                    emptyDefaultModelService);
                    assertThatThrownBy(
                                    () -> noDefaultSupport.resolveAndValidateModelProfileId(actor, null))
                            .isInstanceOf(DomainException.class)
                            .satisfies(
                                    ex -> {
                                        DomainException de = (DomainException) ex;
                                        assertThat(de.getStatus())
                                                .isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY);
                                        assertThat(de.getCode())
                                                .isEqualTo("model_profile_id_required");
                                    });

                    // 验证 prepareExecution 抛出非 DomainException 时补记错误指标并归还并发许可
                    SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();
                    StaticListableBeanFactory beanFactory = new StaticListableBeanFactory();
                    beanFactory.addBean("objectMapper", new ObjectMapper());
                    beanFactory.addBean("meterRegistry", meterRegistry);
                    ModelProfileService failingProfileService =
                            new ModelProfileService(
                                    null,
                                    null,
                                    null,
                                    null,
                                    null,
                                    null,
                                    null,
                                    (McpProperties) null,
                                    LlmProperties.defaults(),
                                    Clock.systemUTC()) {
                                @Override
                                public RuntimeModelProfile resolveRuntimeCredentials(
                                        String profileId) {
                                    throw new IllegalStateException("db_down");
                                }
                            };
                    try (OtlpTraceExporter exporter =
                            new OtlpTraceExporter(
                                    OtlpTracingProperties.defaults(),
                                    beanFactory.getBeanProvider(ObjectMapper.class),
                                    beanFactory.getBeanProvider(MeterRegistry.class))) {
                        RagGraphExecutionService execService =
                                new RagGraphExecutionService(
                                        graphVersionResolver,
                                        searchService,
                                        chunkMapper,
                                        null,
                                        failingProfileService,
                                        exporter,
                                        GraphWorkerProperties.defaults(),
                                        TestProperties.ragExecution(),
                                        beanFactory.getBeanProvider(MeterRegistry.class));
                        int initialPermits = execService.availablePermits();
                        RagExecuteRequest req =
                                new RagExecuteRequest(
                                        BuiltInRagGraphBootstrap.RAG_GRAPH_SLUG,
                                        null,
                                        "报销标准",
                                        List.of("kb_1"),
                                        null,
                                        "prof_boom",
                                        null,
                                        false);
                        assertThatThrownBy(() -> execService.execute(actor, null, req))
                                .isInstanceOf(IllegalStateException.class)
                                .hasMessage("db_down");
                        assertThat(execService.availablePermits()).isEqualTo(initialPermits);
                        Timer errorTimer =
                                meterRegistry
                                        .find("athena.rag.graph.execute")
                                        .tag("status", "error")
                                        .timer();
                        assertThat(errorTimer).isNotNull();
                        assertThat(errorTimer.count()).isEqualTo(1L);
                        execService.shutdown();
                    }
                });
    }

    @FunctionalInterface
    private interface SchemaAction {
        void run(
                JdbcTemplate jdbc,
                KnowledgeChunkMapper chunkMapper,
                GraphVersionMapper graphVersionMapper,
                GraphDefinitionMapper graphDefinitionMapper)
                throws Exception;
    }

    private static void withIsolatedSchema(String prefix, SchemaAction action) throws Exception {
        YamlPropertiesFactoryBean yaml = new YamlPropertiesFactoryBean();
        yaml.setResources(new ClassPathResource("application.yml"));
        Properties defaults = Objects.requireNonNull(yaml.getObject());
        StandardEnvironment env = new StandardEnvironment();
        String baseUrl = env.resolvePlaceholders(defaults.getProperty("spring.datasource.url"));
        String user = env.resolvePlaceholders(defaults.getProperty("spring.datasource.username"));
        String pass = env.resolvePlaceholders(defaults.getProperty("spring.datasource.password"));

        try (Connection probe = DriverManager.getConnection(baseUrl, user, pass)) {
            if (!probe.isValid(2)) {
                Assumptions.assumeTrue(false, "PostgreSQL 不可用，跳过集成测试");
            }
        } catch (SQLException e) {
            Assumptions.assumeTrue(false, "PostgreSQL 连接失败，跳过集成测试: " + e.getMessage());
            return;
        }

        DriverManagerDataSource adminDs = new DriverManagerDataSource(baseUrl, user, pass);
        JdbcTemplate adminJdbc = new JdbcTemplate(adminDs);
        String schema = prefix + "_" + UUID.randomUUID().toString().replace("-", "");
        adminJdbc.execute("CREATE SCHEMA " + schema);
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
            configuration.addMapper(KnowledgeChunkMapper.class);
            configuration.addMapper(GraphVersionMapper.class);
            configuration.addMapper(GraphDefinitionMapper.class);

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
            action.run(
                    jdbc,
                    sqlSession.getMapper(KnowledgeChunkMapper.class),
                    sqlSession.getMapper(GraphVersionMapper.class),
                    sqlSession.getMapper(GraphDefinitionMapper.class));
        } finally {
            adminJdbc.execute("DROP SCHEMA IF EXISTS " + schema + " CASCADE");
        }
    }
}
