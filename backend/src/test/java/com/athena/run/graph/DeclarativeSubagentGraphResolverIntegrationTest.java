package com.athena.run.graph;

import static com.athena.subagent.SubagentPostgresTestSupport.DEFAULT_NOW;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.athena.common.policy.CapabilityPolicy;
import com.athena.config.TestProperties;
import com.athena.config.properties.RunWorkerProperties;
import com.athena.conversation.nodes.LlmNodeRuntime;
import com.athena.graph.checkpoint.entity.GraphRunEntity;
import com.athena.graph.core.NodeContext;
import com.athena.graph.core.NodeStateView;
import com.athena.graph.core.NodeTaskAddress;
import com.athena.graph.core.ResolvedSubgraph;
import com.athena.graph.core.SubgraphLookup;
import com.athena.graph.declarative.RagNodeContract;
import com.athena.graph.runtime.ExecutionIdentity;
import com.athena.graph.runtime.ExecutionObservability;
import com.athena.graph.runtime.ExecutionResources;
import com.athena.graph.runtime.ExecutionSecurity;
import com.athena.knowledge.nodes.BuiltInRagGraphBootstrap;
import com.athena.security.enums.UserRole;
import com.athena.subagent.SubagentPostgresTestSupport;
import com.athena.subagent.entity.SubagentEntity;
import com.athena.subagent.enums.SubagentExecutionMode;
import com.athena.subagent.model.SubagentModels;
import com.athena.tool.pipeline.ToolNodeRuntime;
import com.athena.tool.runtime.RetrievalOptions;
import com.athena.tool.runtime.ToolOptions;

import org.junit.jupiter.api.Test;

import java.util.Map;

class DeclarativeSubagentGraphResolverIntegrationTest {

    @Test
    void resolvesBuiltInDeclarativeSubagentWithPolicyConvergenceAndInputPropagation()
            throws Exception {
        SubagentPostgresTestSupport.withIsolatedSchema(
                "declarative_subagent_resolve",
                ctx -> {
                    SubagentPostgresTestSupport.seedUser(
                            ctx.jdbc(),
                            "usr_admin",
                            "admin@athena.local",
                            UserRole.SUPER_ADMIN,
                            DEFAULT_NOW);
                    BuiltInRagGraphBootstrap bootstrap =
                            new BuiltInRagGraphBootstrap(
                                    ctx.graphBootstrapService(),
                                    ctx.subagentService(),
                                    TestProperties.ragExecution());
                    bootstrap.syncBuiltInRagGraphAndSubagent();
                    // 验证重复调用幂等性
                    bootstrap.syncBuiltInRagGraphAndSubagent();
                    assertEquals(
                            1,
                            ctx.jdbc()
                                    .queryForObject(
                                            "SELECT COUNT(*) FROM graph_definitions WHERE slug = ?",
                                            Integer.class,
                                            BuiltInRagGraphBootstrap.RAG_GRAPH_SLUG));
                    assertEquals(
                            1,
                            ctx.jdbc()
                                    .queryForObject(
                                            "SELECT COUNT(*) FROM graph_versions WHERE id = ?",
                                            Integer.class,
                                            BuiltInRagGraphBootstrap.RAG_GRAPH_VERSION_ID));
                    // 验证 active_version_id 为空时可自动补齐激活
                    ctx.jdbc()
                            .update(
                                    "UPDATE graph_definitions SET active_version_id = NULL WHERE slug = ?",
                                    BuiltInRagGraphBootstrap.RAG_GRAPH_SLUG);
                    bootstrap.syncBuiltInRagGraphAndSubagent();
                    assertEquals(
                            BuiltInRagGraphBootstrap.RAG_GRAPH_VERSION_ID,
                            ctx.jdbc()
                                    .queryForObject(
                                            "SELECT active_version_id FROM graph_definitions WHERE slug = ?",
                                            String.class,
                                            BuiltInRagGraphBootstrap.RAG_GRAPH_SLUG));

                    GraphRunEntity parentRun = new GraphRunEntity();
                    parentRun.setId("run_parent_1");
                    parentRun.setThreadId("thread_parent_1");
                    parentRun.setOwnerId("usr_admin");
                    parentRun.setSessionId(null);
                    parentRun.setModelProfileId("profile_default");
                    parentRun.setMetadata(
                            Map.of(
                                    RagNodeContract.INPUT_PROJECT_ID_KEY,
                                    "proj_alpha",
                                    RagNodeContract.RETRIEVAL_OPTIONS_KEY,
                                    Map.of("custom_flag", true)));

                    AthenaToolPipelineFactory pipelineFactory =
                            new AthenaToolPipelineFactory(null, null, null, null);
                    GraphContextLoader contextLoader =
                            new GraphContextLoader(null, null, null, null, null, null, null);
                    SubagentGraphResolver.Dependencies deps =
                            new SubagentGraphResolver.Dependencies(
                                    ctx.subagentService(),
                                    null,
                                    null,
                                    contextLoader,
                                    null,
                                    pipelineFactory,
                                    RunWorkerProperties.defaults(),
                                    ctx.graphVersionResolver());
                    ToolOptions toolOptions =
                            new ToolOptions(
                                    null,
                                    null,
                                    null,
                                    new RetrievalOptions(7, true, 0.42),
                                    null);
                    SubagentGraphResolver.Context resolverCtx =
                            new SubagentGraphResolver.Context(
                                    parentRun,
                                    null,
                                    toolOptions,
                                    null,
                                    null,
                                    (runView, opts) -> null,
                                    1);
                    SubagentGraphResolver resolver = new SubagentGraphResolver(deps, resolverCtx);

                    ResolvedSubgraph resolved =
                            resolver.resolve(
                                    stateWithArgs(
                                            """
                                            {"subagent_slug":"knowledge_rag","task":"查询报销标准"}
                                            """),
                                    nodeContext("run_parent_1", "thread_parent_1"));

                    assertNotNull(resolved.graph());
                    assertEquals(
                            BuiltInRagGraphBootstrap.RAG_GRAPH_VERSION_ID,
                            resolved.graph().graphVersionId());
                    assertTrue(resolved.independentToolAllowlist());
                    assertTrue(
                            resolved.policy()
                                    .toolPolicy()
                                    .deniedTools()
                                    .containsAll(SubagentModels.FORBIDDEN_TOOL_IDS));
                    assertNotNull(resolved.nodeExtensions().get(SubgraphLookup.class));
                    assertNotNull(resolved.nodeExtensions().get(LlmNodeRuntime.class));
                    assertNotNull(resolved.nodeExtensions().get(ToolNodeRuntime.class));
                    assertEquals("查询报销标准", resolved.input().get(RagNodeContract.CHANNEL_USER_QUERY));
                    assertEquals("查询报销标准", resolved.input().get("user_text"));
                    assertNull(resolved.input().get(RagNodeContract.INPUT_OWNER_ID_KEY));
                    assertEquals(
                            "proj_alpha", resolved.input().get(RagNodeContract.INPUT_PROJECT_ID_KEY));
                    @SuppressWarnings("unchecked")
                    Map<String, Object> retrievalOptions =
                            (Map<String, Object>)
                                    resolved.input().get(RagNodeContract.RETRIEVAL_OPTIONS_KEY);
                    assertEquals(7, retrievalOptions.get(RagNodeContract.OPT_TOP_K));
                    assertEquals(true, retrievalOptions.get(RagNodeContract.OPT_RERANK_ENABLED));
                    assertEquals(0.42, retrievalOptions.get(RagNodeContract.OPT_SCORE_THRESHOLD));
                    assertEquals(true, retrievalOptions.get("custom_flag"));

                    // 验证显式关闭知识库（knowledge_base_ids = []）时 SubagentGraphResolver 对称拒绝 knowledge_rag
                    GraphRunEntity disabledKbRun = new GraphRunEntity();
                    disabledKbRun.setId("run_parent_disabled");
                    disabledKbRun.setThreadId("thread_parent_disabled");
                    disabledKbRun.setOwnerId("usr_admin");
                    disabledKbRun.setSessionId(null);
                    disabledKbRun.setModelProfileId("profile_default");
                    disabledKbRun.setMetadata(
                            Map.of(RagNodeContract.INPUT_KNOWLEDGE_BASE_IDS_KEY, java.util.List.of()));
                    SubagentGraphResolver disabledResolver =
                            new SubagentGraphResolver(
                                    deps,
                                    new SubagentGraphResolver.Context(
                                            disabledKbRun,
                                            null,
                                            toolOptions,
                                            null,
                                            null,
                                            (runView, opts) -> null,
                                            1));
                    ResolvedSubgraph blocked =
                            disabledResolver.resolve(
                                    stateWithArgs(
                                            """
                                            {"subagent_slug":"knowledge_rag","task":"查询报销标准"}
                                            """),
                                    nodeContext("run_parent_disabled", "thread_parent_disabled"));
                    assertNull(blocked.graph());

                    // 验证目标图缺失时降级为 ResolvedSubgraph.notFound()
                    SubagentEntity broken = ctx.subagentMapper().selectById("subagent_knowledge_rag");
                    broken.setGraphSlug("missing_graph_slug");
                    broken.setGraphVersionId(null);
                    ctx.subagentMapper().updateById(broken);

                    ResolvedSubgraph missing =
                            resolver.resolve(
                                    stateWithArgs(
                                            """
                                            {"subagent_slug":"knowledge_rag","task":"查询报销标准"}
                                            """),
                                    nodeContext("run_parent_1", "thread_parent_1"));
                    assertNull(missing.graph());
                });
    }

    @Test
    void executesResolvedBuiltInDeclarativeSubgraphEndToEndAndReturnsFinalAnswer()
            throws Exception {
        org.springframework.beans.factory.config.YamlPropertiesFactoryBean yaml =
                new org.springframework.beans.factory.config.YamlPropertiesFactoryBean();
        yaml.setResources(new org.springframework.core.io.ClassPathResource("application.yml"));
        java.util.Properties defaults = java.util.Objects.requireNonNull(yaml.getObject());
        org.springframework.core.env.StandardEnvironment env =
                new org.springframework.core.env.StandardEnvironment();
        String baseUrl = env.resolvePlaceholders(defaults.getProperty("spring.datasource.url"));
        String user = env.resolvePlaceholders(defaults.getProperty("spring.datasource.username"));
        String pass = env.resolvePlaceholders(defaults.getProperty("spring.datasource.password"));

        try (java.sql.Connection conn = java.sql.DriverManager.getConnection(baseUrl, user, pass)) {
            assertTrue(conn.isValid(2));
        } catch (java.sql.SQLException e) {
            org.junit.jupiter.api.Assumptions.assumeTrue(
                    false, "PostgreSQL unavailable: " + e.getMessage());
            return;
        }

        String schema =
                "it_sub_rag_" + java.util.UUID.randomUUID().toString().replace("-", "").substring(0, 10);
        org.springframework.jdbc.core.JdbcTemplate adminJdbc =
                new org.springframework.jdbc.core.JdbcTemplate(
                        new org.springframework.jdbc.datasource.DriverManagerDataSource(
                                baseUrl, user, pass));
        adminJdbc.execute("CREATE SCHEMA " + schema);

        com.sun.net.httpserver.HttpServer embeddingServer =
                com.sun.net.httpserver.HttpServer.create(
                        new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        embeddingServer.createContext(
                "/v1/embeddings",
                exchange -> {
                    byte[] body =
                            "{\"data\":[{\"index\":0,\"embedding\":[0.1,0.2,0.3,0.4]}]}"
                                    .getBytes(java.nio.charset.StandardCharsets.UTF_8);
                    exchange.getResponseHeaders().add("Content-Type", "application/json");
                    exchange.sendResponseHeaders(200, body.length);
                    exchange.getResponseBody().write(body);
                    exchange.close();
                });
        embeddingServer.start();

        com.sun.net.httpserver.HttpServer qdrantServer =
                com.sun.net.httpserver.HttpServer.create(
                        new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        qdrantServer.createContext(
                "/collections/athena_knowledge_sub_it/points/query",
                exchange -> {
                    byte[] body =
                            """
                            {
                              "result": {
                                "points": [
                                  {"id": "00000000-0000-0000-0000-000000000001", "score": 0.92, "payload": {"chunk_id": "chk_sub_1"}}
                                ]
                              },
                              "status": "ok"
                            }
                            """
                                    .getBytes(java.nio.charset.StandardCharsets.UTF_8);
                    exchange.getResponseHeaders().add("Content-Type", "application/json");
                    exchange.sendResponseHeaders(200, body.length);
                    exchange.getResponseBody().write(body);
                    exchange.close();
                });
        qdrantServer.start();

        com.sun.net.httpserver.HttpServer rerankServer =
                com.sun.net.httpserver.HttpServer.create(
                        new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        rerankServer.createContext(
                "/rerank",
                exchange -> {
                    byte[] body =
                            "{\"results\":[{\"index\":0,\"relevance_score\":2.0}]}"
                                    .getBytes(java.nio.charset.StandardCharsets.UTF_8);
                    exchange.getResponseHeaders().add("Content-Type", "application/json");
                    exchange.sendResponseHeaders(200, body.length);
                    exchange.getResponseBody().write(body);
                    exchange.close();
                });
        rerankServer.start();

        okhttp3.OkHttpClient httpClient = new okhttp3.OkHttpClient();
        try {
            String sep = baseUrl.contains("?") ? "&" : "?";
            org.springframework.jdbc.datasource.DriverManagerDataSource ds =
                    new org.springframework.jdbc.datasource.DriverManagerDataSource(
                            baseUrl + sep + "currentSchema=" + schema + ",public", user, pass);
            org.springframework.jdbc.core.JdbcTemplate jdbc =
                    new org.springframework.jdbc.core.JdbcTemplate(ds);
            org.flywaydb.core.Flyway.configure()
                    .dataSource(ds)
                    .schemas(schema)
                    .defaultSchema(schema)
                    .locations("classpath:db/migration")
                    .load()
                    .migrate();

            com.baomidou.mybatisplus.core.MybatisConfiguration configuration =
                    new com.baomidou.mybatisplus.core.MybatisConfiguration();
            configuration.setMapUnderscoreToCamelCase(true);
            configuration.setDefaultEnumTypeHandler(
                    com.baomidou.mybatisplus.core.handlers.MybatisEnumTypeHandler.class);
            configuration.addMapper(com.athena.knowledge.mapper.KnowledgeBaseMapper.class);
            configuration.addMapper(com.athena.knowledge.mapper.KnowledgeDocumentMapper.class);
            configuration.addMapper(com.athena.knowledge.mapper.KnowledgeJobMapper.class);
            configuration.addMapper(com.athena.knowledge.mapper.KnowledgeChunkMapper.class);
            configuration.addMapper(com.athena.knowledge.mapper.ProjectKnowledgeBaseMapper.class);
            configuration.addMapper(com.athena.project.mapper.ProjectMapper.class);
            configuration.addMapper(com.athena.org.mapper.UserMapper.class);
            configuration.addMapper(com.athena.org.mapper.DepartmentMapper.class);
            configuration.addMapper(com.athena.org.mapper.UserDepartmentMapper.class);
            configuration.addMapper(com.athena.org.mapper.DeptAdminScopeMapper.class);
            configuration.addMapper(com.athena.access.mapper.ResourceVisibilityGrantMapper.class);
            configuration.addMapper(com.athena.auth.mapper.AuthSessionMapper.class);
            configuration.addMapper(com.athena.graph.checkpoint.mapper.GraphVersionMapper.class);
            configuration.addMapper(com.athena.graph.checkpoint.mapper.GraphDefinitionMapper.class);
            configuration.addMapper(com.athena.subagent.mapper.SubagentMapper.class);
            configuration.addMapper(com.athena.llm.mapper.LlmProviderMapper.class);
            configuration.addMapper(com.athena.llm.mapper.LlmModelProfileVersionMapper.class);
            configuration.addMapper(com.athena.llm.mapper.LlmDefaultModelProfileMapper.class);
            configuration.addMapper(com.athena.llm.mapper.LlmCompressionPolicyVersionMapper.class);
            configuration.addMapper(com.athena.llm.mapper.LlmCurrentCompressionPolicyMapper.class);

            com.baomidou.mybatisplus.extension.plugins.MybatisPlusInterceptor interceptor =
                    new com.baomidou.mybatisplus.extension.plugins.MybatisPlusInterceptor();
            interceptor.addInnerInterceptor(
                    new com.baomidou.mybatisplus.extension.plugins.inner.PaginationInnerInterceptor(
                            com.baomidou.mybatisplus.annotation.DbType.POSTGRE_SQL));
            com.baomidou.mybatisplus.extension.spring.MybatisSqlSessionFactoryBean factoryBean =
                    new com.baomidou.mybatisplus.extension.spring.MybatisSqlSessionFactoryBean();
            factoryBean.setDataSource(ds);
            factoryBean.setConfiguration(configuration);
            factoryBean.setPlugins(interceptor);
            com.baomidou.mybatisplus.core.config.GlobalConfig globalConfig =
                    new com.baomidou.mybatisplus.core.config.GlobalConfig();
            com.baomidou.mybatisplus.core.config.GlobalConfig.DbConfig dbConfig =
                    new com.baomidou.mybatisplus.core.config.GlobalConfig.DbConfig();
            dbConfig.setIdType(com.baomidou.mybatisplus.annotation.IdType.INPUT);
            globalConfig.setDbConfig(dbConfig);
            factoryBean.setGlobalConfig(globalConfig);

            org.mybatis.spring.SqlSessionTemplate sqlSession =
                    new org.mybatis.spring.SqlSessionTemplate(
                            java.util.Objects.requireNonNull(factoryBean.getObject()));

            java.time.Clock clock = java.time.Clock.fixed(DEFAULT_NOW, java.time.ZoneOffset.UTC);
            com.athena.org.service.UserLookupService userLookupService =
                    new com.athena.org.service.UserLookupService(
                            sqlSession.getMapper(com.athena.org.mapper.UserMapper.class));
            com.athena.access.service.AccessPolicyService accessPolicyService =
                    new com.athena.access.service.AccessPolicyService(
                            userLookupService,
                            sqlSession.getMapper(com.athena.org.mapper.DepartmentMapper.class),
                            sqlSession.getMapper(com.athena.org.mapper.UserDepartmentMapper.class),
                            sqlSession.getMapper(com.athena.org.mapper.DeptAdminScopeMapper.class),
                            sqlSession.getMapper(
                                    com.athena.access.mapper.ResourceVisibilityGrantMapper.class),
                            clock);
            com.athena.project.service.ProjectService projectService =
                    new com.athena.project.service.ProjectService(
                            sqlSession.getMapper(com.athena.project.mapper.ProjectMapper.class),
                            null,
                            clock,
                            null,
                            null);
            com.athena.knowledge.service.KnowledgeService knowledgeService =
                    new com.athena.knowledge.service.KnowledgeService(
                            sqlSession.getMapper(
                                    com.athena.knowledge.mapper.KnowledgeBaseMapper.class),
                            sqlSession.getMapper(
                                    com.athena.knowledge.mapper.KnowledgeDocumentMapper.class),
                            sqlSession.getMapper(
                                    com.athena.knowledge.mapper.KnowledgeJobMapper.class),
                            sqlSession.getMapper(
                                    com.athena.knowledge.mapper.ProjectKnowledgeBaseMapper.class),
                            accessPolicyService,
                            projectService,
                            clock);

            com.athena.config.properties.EmbeddingProperties embeddingProps =
                    new com.athena.config.properties.EmbeddingProperties(
                            "http://127.0.0.1:" + embeddingServer.getAddress().getPort() + "/v1",
                            "emb-key",
                            "BAAI/bge-m3",
                            4,
                            false,
                            5.0,
                            16);
            com.athena.knowledge.client.RemoteEmbeddingClient embeddingClient =
                    new com.athena.knowledge.client.RemoteEmbeddingClient(
                            embeddingProps, httpClient);
            com.athena.knowledge.client.QdrantClient qdrantClient =
                    new com.athena.knowledge.client.QdrantClient(
                            new com.athena.config.properties.QdrantProperties(
                                    "http://127.0.0.1:" + qdrantServer.getAddress().getPort(),
                                    "",
                                    "athena_knowledge_sub_it",
                                    "athena_memories_sub_it",
                                    "athena_graph_store_sub_it",
                                    5),
                            embeddingProps,
                            httpClient);
            io.micrometer.core.instrument.simple.SimpleMeterRegistry subMeterRegistry =
                    new io.micrometer.core.instrument.simple.SimpleMeterRegistry();
            org.springframework.beans.factory.support.StaticListableBeanFactory beanFactory =
                    new org.springframework.beans.factory.support.StaticListableBeanFactory();
            beanFactory.addBean("meterRegistry", subMeterRegistry);
            com.athena.knowledge.client.RemoteRerankClient rerankClient =
                    new com.athena.knowledge.client.RemoteRerankClient(
                            new com.athena.config.properties.RerankProperties(
                                    "http://127.0.0.1:" + rerankServer.getAddress().getPort(),
                                    null,
                                    "BAAI/bge-reranker-v2-m3",
                                    32,
                                    0.5,
                                    com.athena.config.properties.RerankProperties.ScoreNormalization
                                            .SIGMOID,
                                    3.0,
                                    0),
                            httpClient,
                            beanFactory.getBeanProvider(
                                    io.micrometer.core.instrument.MeterRegistry.class));

            com.athena.knowledge.service.KnowledgeSearchService searchService =
                    new com.athena.knowledge.service.KnowledgeSearchService(
                            knowledgeService,
                            sqlSession.getMapper(
                                    com.athena.knowledge.mapper.KnowledgeBaseMapper.class),
                            sqlSession.getMapper(
                                    com.athena.knowledge.mapper.KnowledgeChunkMapper.class),
                            new com.athena.knowledge.pipeline.ChineseTokenizer(),
                            embeddingClient,
                            new com.athena.llm.client.TokenCounter(),
                            com.athena.config.properties.KnowledgeWorkerProperties.defaults(),
                            rerankClient,
                            qdrantClient,
                            null);

            com.athena.knowledge.nodes.KnowledgeRetrieveNodeHandlerProvider retrieveProvider =
                    new com.athena.knowledge.nodes.KnowledgeRetrieveNodeHandlerProvider(
                            searchService,
                            TestProperties.ragExecution(),
                            beanFactory.getBeanProvider(
                                    io.micrometer.core.instrument.MeterRegistry.class));
            com.athena.knowledge.nodes.KnowledgeRerankNodeHandlerProvider rerankProvider =
                    new com.athena.knowledge.nodes.KnowledgeRerankNodeHandlerProvider(
                            searchService,
                            TestProperties.ragExecution(),
                            beanFactory.getBeanProvider(
                                    io.micrometer.core.instrument.MeterRegistry.class));
            com.athena.graph.nodes.DeclarativeNodeActionRegistry actionRegistry =
                    new com.athena.graph.nodes.DeclarativeNodeActionRegistry(
                            java.util.List.of(
                                    new com.athena.conversation.nodes.LlmNodeHandlerProvider(),
                                    retrieveProvider,
                                    rerankProvider));
            com.athena.graph.declarative.GraphVersionResolver graphVersionResolver =
                    new com.athena.graph.declarative.GraphVersionResolver(
                            sqlSession.getMapper(
                                    com.athena.graph.checkpoint.mapper.GraphVersionMapper.class),
                            new com.athena.graph.declarative.CelExpressionEngine(),
                            actionRegistry);
            com.athena.graph.declarative.BuiltInGraphBootstrapService bootstrapService =
                    new com.athena.graph.declarative.BuiltInGraphBootstrapService(
                            sqlSession.getMapper(
                                    com.athena.graph.checkpoint.mapper.GraphDefinitionMapper.class),
                            sqlSession.getMapper(
                                    com.athena.graph.checkpoint.mapper.GraphVersionMapper.class));
            com.athena.subagent.service.SubagentService subagentService =
                    new com.athena.subagent.service.SubagentService(
                            sqlSession.getMapper(com.athena.subagent.mapper.SubagentMapper.class),
                            sqlSession.getMapper(
                                    com.athena.llm.mapper.LlmModelProfileVersionMapper.class),
                            accessPolicyService,
                            graphVersionResolver);

            String secretKeyB64 = java.util.Base64.getEncoder().encodeToString(new byte[32]);
            com.athena.config.properties.McpProperties mcpProperties =
                    TestProperties.mcp().secretKey(secretKeyB64).build();
            com.athena.security.crypto.SecretCipher.SealedSecrets encryptedKey =
                    com.athena.security.crypto.SecretCipher.initCipher(mcpProperties)
                            .seal(
                                    "prov_sub",
                                    com.athena.common.enums.SecretPurpose.LLM_PROVIDER_API_KEY,
                                    Map.of("api_key", "test-api-key"));

            SubagentPostgresTestSupport.seedUser(
                    jdbc, "usr_admin", "admin@athena.local", UserRole.SUPER_ADMIN, DEFAULT_NOW);
            jdbc.update(
                    """
                    INSERT INTO llm_providers(
                        id, name, driver_key, base_url, api_key_ciphertext, api_key_nonce,
                        api_key_encryption_key_version, enabled, version, created_at, updated_at
                    ) VALUES ('prov_sub', 'Test Provider', 'openai_compatible', 'http://localhost', ?, ?, ?, true, 1, ?, ?)
                    """,
                    encryptedKey.ciphertext(),
                    encryptedKey.nonce(),
                    encryptedKey.keyVersion(),
                    java.sql.Timestamp.from(DEFAULT_NOW),
                    java.sql.Timestamp.from(DEFAULT_NOW));
            jdbc.update(
                    """
                    INSERT INTO llm_model_profile_versions(
                        id, name, protocol, base_url, model, context_window_tokens, tokenizer_encoding,
                        supports_stream, supports_tools, supports_parallel_tool_calls, max_output_tokens,
                        request_timeout_seconds, execution_timeout_seconds, max_concurrency, enabled,
                        visible_to_users, supports_vision, version, created_at, updated_at, provider_id,
                        sync_source, sync_status
                    ) VALUES (
                        'profile_default', 'Default', 'chat_completions', 'http://localhost', 'gpt',
                        128000, 'cl100k_base', true, true, false, 4096, 30, 60, 4, true, true,
                        false, 1, ?, ?, 'prov_sub', 'manual', 'active'
                    )
                    """,
                    java.sql.Timestamp.from(DEFAULT_NOW),
                    java.sql.Timestamp.from(DEFAULT_NOW));
            jdbc.update(
                    """
                    INSERT INTO knowledge_bases(id, owner_id, name, visibility_scope, created_at, updated_at)
                    VALUES ('kb_sub', 'usr_admin', '制度库', 'personal', ?, ?)
                    """,
                    java.sql.Timestamp.from(DEFAULT_NOW),
                    java.sql.Timestamp.from(DEFAULT_NOW));
            jdbc.update(
                    """
                    INSERT INTO knowledge_documents(id, owner_id, knowledge_base_id, title, created_at, updated_at)
                    VALUES ('doc_sub', 'usr_admin', 'kb_sub', '差旅规定', ?, ?)
                    """,
                    java.sql.Timestamp.from(DEFAULT_NOW),
                    java.sql.Timestamp.from(DEFAULT_NOW));
            jdbc.update(
                    """
                    INSERT INTO knowledge_document_versions(
                        id, document_id, owner_id, source_text, content_sha256,
                        embedding_profile_id, status, warnings, chunk_count, created_at, completed_at
                    ) VALUES ('ver_sub', 'doc_sub', 'usr_admin', '一线城市住宿上限 600 元', 'sha_sub', ?, 'ready', '[]'::jsonb, 1, ?, ?)
                    """,
                    embeddingClient.profileId(),
                    java.sql.Timestamp.from(DEFAULT_NOW),
                    java.sql.Timestamp.from(DEFAULT_NOW));
            jdbc.update(
                    "UPDATE knowledge_documents SET active_version_id = 'ver_sub' WHERE id = 'doc_sub'");
            jdbc.update(
                    """
                    INSERT INTO knowledge_chunks(id, document_id, version_id, ordinal, content, locator, token_count)
                    VALUES ('chk_sub_1', 'doc_sub', 'ver_sub', 0, '一线城市住宿上限 600 元', '{"kind":"text"}'::jsonb, 12)
                    """);

            BuiltInRagGraphBootstrap bootstrap =
                    new BuiltInRagGraphBootstrap(
                            bootstrapService, subagentService, TestProperties.ragExecution());
            bootstrap.syncBuiltInRagGraphAndSubagent();

            java.util.concurrent.atomic.AtomicInteger llmStep =
                    new java.util.concurrent.atomic.AtomicInteger(0);
            com.athena.llm.client.LlmClient scriptedLlmClient =
                    new com.athena.llm.client.LlmClient() {
                        @Override
                        public java.time.Duration getCancelPollInterval() {
                            return java.time.Duration.ofMillis(50);
                        }

                        @Override
                        public com.athena.llm.client.LlmCompleteResult complete(
                                com.athena.llm.model.LlmModels.RuntimeModelProfile runtime,
                                com.athena.llm.client.LlmRequest request) {
                            throw new UnsupportedOperationException("unused");
                        }

                        @Override
                        public com.athena.llm.client.LlmStreamResult stream(
                                com.athena.llm.model.LlmModels.RuntimeModelProfile runtime,
                                com.athena.llm.client.LlmRequest request,
                                com.athena.llm.client.LlmStreamListener listener,
                                com.athena.common.execution.ExecutionControl control) {
                            String json =
                                    switch (llmStep.getAndIncrement()) {
                                        case 0 -> "{\"queries\":[\"一线城市差旅住宿\"]}";
                                        case 1 ->
                                                "{\"sufficiency\":\"SUFFICIENT\",\"missing_aspects\":[],\"retry_guidance\":\"\"}";
                                        default ->
                                                "{\"answer\":\"一线城市住宿上限为 600 元 [1]。\",\"sufficiency\":\"SUFFICIENT\",\"citations\":[{\"index\":1,\"chunk_id\":\"chk_sub_1\",\"document_id\":\"doc_sub\",\"excerpt\":\"一线城市住宿上限 600 元\"}],\"diagnostics\":{}}";
                                    };
                            return new com.athena.llm.client.LlmStreamResult(
                                    json,
                                    "",
                                    java.util.List.of(),
                                    com.athena.llm.client.LlmFinishReason.STOP,
                                    new com.athena.llm.client.LlmUsage(10, 5, 0));
                        }
                    };

            com.athena.llm.service.ModelProfileService modelProfileService =
                    new com.athena.llm.service.ModelProfileService(
                            sqlSession.getMapper(
                                    com.athena.llm.mapper.LlmModelProfileVersionMapper.class),
                            sqlSession.getMapper(com.athena.llm.mapper.LlmProviderMapper.class),
                            new com.athena.llm.provider.LlmProviderDriverRegistry(
                                    java.util.List.of()),
                            sqlSession.getMapper(
                                    com.athena.llm.mapper.LlmDefaultModelProfileMapper.class),
                            sqlSession.getMapper(
                                    com.athena.llm.mapper.LlmCompressionPolicyVersionMapper.class),
                            sqlSession.getMapper(
                                    com.athena.llm.mapper.LlmCurrentCompressionPolicyMapper.class),
                            new com.athena.auth.service.SuperAdminSessionVerifier(
                                    sqlSession.getMapper(
                                            com.athena.auth.mapper.AuthSessionMapper.class),
                                    userLookupService,
                                    clock),
                            mcpProperties,
                            com.athena.config.properties.LlmProperties.defaults(),
                            clock);

            GraphRunEntity parentRun = new GraphRunEntity();
            parentRun.setId("run_parent_exec");
            parentRun.setThreadId("thread_parent_exec");
            parentRun.setOwnerId("usr_admin");
            parentRun.setSessionId(null);
            parentRun.setModelProfileId("profile_default");
            parentRun.setMetadata(
                    Map.of(
                            RagNodeContract.INPUT_KNOWLEDGE_BASE_IDS_KEY,
                            java.util.List.of("kb_sub")));

            AthenaToolPipelineFactory pipelineFactory =
                    new AthenaToolPipelineFactory(null, null, null, null);
            GraphContextLoader contextLoader =
                    new GraphContextLoader(null, null, null, null, null, null, null);
            SubagentGraphResolver.Dependencies deps =
                    new SubagentGraphResolver.Dependencies(
                            subagentService,
                            modelProfileService,
                            null,
                            contextLoader,
                            scriptedLlmClient,
                            pipelineFactory,
                            RunWorkerProperties.defaults(),
                            graphVersionResolver);
            SubagentGraphResolver resolver =
                    new SubagentGraphResolver(
                            deps,
                            new SubagentGraphResolver.Context(
                                    parentRun,
                                    null,
                                    ToolOptions.DEFAULT,
                                    null,
                                    null,
                                    (runView, opts) -> null,
                                    1));
            ResolvedSubgraph resolved =
                    resolver.resolve(
                            stateWithArgs(
                                    """
                                    {"subagent_slug":"knowledge_rag","task":"查询一线城市住宿标准"}
                                    """),
                            nodeContext("run_parent_exec", "thread_parent_exec"));
            assertNotNull(resolved.graph());

            com.athena.graph.runtime.DefaultPregelRunner runner =
                    new com.athena.graph.runtime.DefaultPregelRunner(
                            com.athena.config.properties.GraphWorkerProperties.defaults());
            ExecutionIdentity subIdentity =
                    new ExecutionIdentity(
                            "run_sub_exec",
                            "thread_parent_exec",
                            "branch_main",
                            "w-sub",
                            0L,
                            null,
                            null);
            com.athena.graph.runtime.ExecutionRuntimeContext subRuntimeContext =
                    new com.athena.graph.runtime.ExecutionRuntimeContext(
                            subIdentity,
                            com.athena.graph.runtime.ExecutionLifecycle.forIdentity(subIdentity),
                            new ExecutionSecurity(
                                    resolved.policy(),
                                    com.athena.common.store.StoreAccessContext.superAdmin(
                                            "usr_admin", "default")),
                            ExecutionResources.empty(subIdentity),
                            ExecutionObservability.noop(),
                            resolved.nodeExtensions());
            com.athena.graph.runtime.RunExecutionResult result =
                    com.athena.graph.runtime.ExecutionRuntimeScope.supplyWith(
                            subRuntimeContext,
                            () ->
                                    runner.execute(
                                            resolved.graph(),
                                            new com.athena.graph.runtime.RunTrigger
                                                    .InitialInputTrigger(
                                                    "thread_parent_exec",
                                                    "branch_main",
                                                    null,
                                                    resolved.input()),
                                            new SimpleCheckpointer()));
            assertEquals("COMPLETED", result.status().value());
            @SuppressWarnings("unchecked")
            Map<String, Object> finalAnswer =
                    (Map<String, Object>)
                            result.finalState().get(RagNodeContract.CHANNEL_FINAL_ANSWER);
            assertNotNull(finalAnswer);
            assertEquals("SUFFICIENT", finalAnswer.get("sufficiency"));
            assertTrue(String.valueOf(finalAnswer.get("answer")).contains("600 元"));
            var subRetrieveTimer =
                    subMeterRegistry
                            .find("athena.knowledge.retrieve.duration")
                            .tag("outcome", "success")
                            .timer();
            assertNotNull(subRetrieveTimer);
            assertTrue(subRetrieveTimer.count() >= 1L);
            retrieveProvider.shutdown();
        } finally {
            embeddingServer.stop(0);
            qdrantServer.stop(0);
            rerankServer.stop(0);
            httpClient.dispatcher().executorService().shutdown();
            httpClient.connectionPool().evictAll();
            adminJdbc.execute("DROP SCHEMA IF EXISTS " + schema + " CASCADE");
        }
    }

    private static final class SimpleCheckpointer
            implements com.athena.graph.checkpoint.Checkpointer {
        private final Map<String, com.athena.graph.checkpoint.model.LoadedCheckpoint> map =
                new java.util.concurrent.ConcurrentHashMap<>();
        private volatile String latestId;

        @Override
        public void appendWrites(
                java.util.List<com.athena.graph.checkpoint.model.TaskWriteRecord> writes) {}

        @Override
        public void commitSuperstep(
                com.athena.graph.core.CompiledGraph graph,
                com.athena.graph.checkpoint.model.SuperstepCommitRequest req) {
            com.athena.graph.checkpoint.model.LoadedCheckpoint cp =
                    new com.athena.graph.checkpoint.model.LoadedCheckpoint(
                            req.threadId(),
                            req.checkpointNs(),
                            req.checkpointId(),
                            req.parentCheckpointId(),
                            req.graphVersionId(),
                            null,
                            req.superstep(),
                            com.athena.graph.checkpoint.enums.CheckpointStatus.COMMITTED,
                            new java.util.LinkedHashMap<>(req.channelValues()),
                            new java.util.LinkedHashMap<>(req.channelVersions()),
                            new java.util.LinkedHashMap<>(req.versionsSeen()),
                            req.nextFrontier(),
                            Map.of());
            map.put(req.checkpointId(), cp);
            latestId = req.checkpointId();
        }

        @Override
        public void commitInterrupt(
                com.athena.graph.core.CompiledGraph graph,
                com.athena.graph.checkpoint.model.InterruptCommitRequest request) {}

        @Override
        public java.util.Optional<com.athena.graph.checkpoint.model.LoadedCheckpoint> loadCheckpoint(
                com.athena.graph.core.CompiledGraph graph,
                String threadId,
                String checkpointNs,
                String checkpointId) {
            return java.util.Optional.ofNullable(map.get(checkpointId));
        }

        @Override
        public java.util.Optional<com.athena.graph.checkpoint.model.LoadedCheckpoint>
                loadLatestCheckpoint(
                        com.athena.graph.core.CompiledGraph graph,
                        String threadId,
                        String checkpointNs) {
            return latestId == null
                    ? java.util.Optional.empty()
                    : java.util.Optional.ofNullable(map.get(latestId));
        }

        @Override
        public java.util.List<com.athena.graph.checkpoint.entity.CheckpointWriteEntity> loadWrites(
                String threadId, String checkpointNs, String targetCheckpointId) {
            return java.util.List.of();
        }

        @Override
        public java.util.List<com.athena.graph.checkpoint.entity.CheckpointWriteEntity>
                loadWritesByRunAndSuperstep(String runId, String checkpointNs, int superstep) {
            return java.util.List.of();
        }
    }

    private static NodeStateView stateWithArgs(String argumentsJson) {
        Map<String, Object> input = Map.of("arguments_json", argumentsJson);
        return new NodeStateView() {
            @Override
            public Object get(String channelName) {
                return null;
            }

            @Override
            public <T> T get(String channelName, Class<T> type) {
                return null;
            }

            @Override
            public long versionOf(String channelName) {
                return 0;
            }

            @Override
            public Map<String, Object> inputPayload() {
                return input;
            }

            @Override
            public Map<String, Object> snapshot() {
                return Map.of();
            }
        };
    }

    private static NodeContext nodeContext(String runId, String threadId) {
        ExecutionIdentity identity =
                new ExecutionIdentity(runId, threadId, "branch_main", "worker-it", 0L, null, null);
        return new NodeContext(
                new NodeTaskAddress(threadId, runId, "", "ckpt_1", "task_1", 0),
                Map.of(),
                () -> false,
                new ExecutionSecurity(CapabilityPolicy.defaults(), null),
                ExecutionResources.empty(identity),
                ExecutionObservability.noop(),
                Map.of());
    }
}
