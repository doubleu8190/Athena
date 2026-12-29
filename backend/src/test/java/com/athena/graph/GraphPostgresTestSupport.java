package com.athena.graph;

import com.athena.common.ThrowingConsumer;
import static org.junit.jupiter.api.Assertions.fail;

import com.athena.common.Ids;
import com.athena.config.properties.GraphWorkerProperties;
import com.athena.config.properties.RunWorkerProperties;
import com.athena.config.typehandler.JsonbListMapTypeHandler;
import com.athena.config.typehandler.JsonbMapTypeHandler;
import com.athena.config.typehandler.StringArrayTypeHandler;
import com.athena.graph.artifact.GraphArtifactStore;
import com.athena.graph.checkpoint.LeasedCheckpointStore;
import com.athena.graph.checkpoint.entity.GraphDefinitionEntity;
import com.athena.graph.checkpoint.entity.GraphRunEntity;
import com.athena.graph.checkpoint.entity.GraphVersionEntity;
import com.athena.graph.checkpoint.entity.ThreadBranchEntity;
import com.athena.graph.checkpoint.entity.ThreadEntity;
import com.athena.graph.checkpoint.enums.GraphKind;
import com.athena.graph.checkpoint.enums.GraphRunStatus;
import com.athena.graph.checkpoint.enums.GraphRunTriggerType;
import com.athena.graph.checkpoint.enums.GraphVersionStatus;
import com.athena.graph.checkpoint.enums.ThreadBranchStatus;
import com.athena.graph.checkpoint.mapper.CheckpointBlobMapper;
import com.athena.graph.checkpoint.mapper.CheckpointMapper;
import com.athena.graph.checkpoint.mapper.CheckpointWriteMapper;
import com.athena.graph.checkpoint.mapper.GraphArtifactMapper;
import com.athena.graph.checkpoint.mapper.GraphDefinitionMapper;
import com.athena.graph.checkpoint.mapper.GraphRunMapper;
import com.athena.graph.checkpoint.mapper.GraphVersionMapper;
import com.athena.graph.checkpoint.mapper.InterruptTicketMapper;
import com.athena.graph.checkpoint.mapper.ThreadBranchMapper;
import com.athena.graph.checkpoint.mapper.ThreadMapper;
import com.athena.tool.pipeline.ToolEffectLedgerMapper;
import com.athena.graph.checkpoint.typehandler.ChannelVersionsTypeHandler;
import com.athena.graph.checkpoint.typehandler.NextFrontierTypeHandler;
import com.athena.graph.checkpoint.typehandler.VersionsSeenTypeHandler;
import com.athena.graph.core.CompiledGraph;
import com.athena.graph.core.StateCodecRegistry;
import com.athena.graph.declarative.CelExpressionEngine;
import com.athena.graph.declarative.GraphVersionResolver;
import com.athena.graph.nodes.DeclarativeNodeActionRegistry;
import com.athena.approval.InterruptRoutingResolver;
import com.athena.graph.projection.ConversationMessageViewMapper;
import com.athena.conversation.projection.PostgresCqrsProjector;
import com.athena.graph.projection.RunStepMetricMapper;
import com.athena.graph.projection.ToolCallAuditMapper;
import com.athena.graph.runtime.DefaultPregelRunner;
import com.athena.run.graph.AthenaGraphRunRuntimeFactory;
import com.athena.run.graph.AthenaToolPipelineFactory;
import com.athena.run.scheduler.GraphExecutionControlRegistry;
import com.athena.graph.runtime.GraphRegistry;
import com.athena.run.scheduler.GraphRunScheduler;
import com.athena.memory.store.GraphStoreItemMapper;
import com.athena.memory.store.GraphStoreVectorIndex;
import com.athena.memory.store.PostgresGraphStore;
import com.baomidou.mybatisplus.annotation.DbType;
import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.config.GlobalConfig;
import com.baomidou.mybatisplus.core.handlers.MybatisEnumTypeHandler;
import com.baomidou.mybatisplus.extension.plugins.MybatisPlusInterceptor;
import com.baomidou.mybatisplus.extension.plugins.inner.PaginationInnerInterceptor;
import com.baomidou.mybatisplus.extension.spring.MybatisSqlSessionFactoryBean;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Properties;
import java.util.UUID;
import org.apache.ibatis.session.SqlSessionFactory;
import org.apache.ibatis.type.TypeHandlerRegistry;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Assumptions;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.beans.factory.config.YamlPropertiesFactoryBean;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;

public final class GraphPostgresTestSupport {

    private static final String REQUIRE_POSTGRES_PROPERTY = "athena.test.requirePostgres";
    private static final String REQUIRE_POSTGRES_ENV = "ATHENA_TEST_REQUIRE_POSTGRES";

    private GraphPostgresTestSupport() {
    }

public record GraphTestContext(
            JdbcTemplate jdbc,
            TransactionTemplate tx,
            StateCodecRegistry codecRegistry,
            GraphDefinitionMapper graphDefinitionMapper,
            GraphVersionMapper graphVersionMapper,
            ThreadMapper threadMapper,
            ThreadBranchMapper threadBranchMapper,
            GraphRunMapper graphRunMapper,
            CheckpointMapper checkpointMapper,
            CheckpointBlobMapper checkpointBlobMapper,
            CheckpointWriteMapper checkpointWriteMapper,
            GraphArtifactMapper graphArtifactMapper,
            InterruptTicketMapper interruptTicketMapper,
            ToolEffectLedgerMapper toolEffectLedgerMapper,
            LeasedCheckpointStore checkpointer,
            DefaultPregelRunner runner,
            GraphRegistry graphRegistry,
            GraphVersionResolver graphVersionResolver,
            GraphExecutionControlRegistry controlRegistry,
            GraphRunScheduler scheduler,
            GraphStoreItemMapper graphStoreItemMapper,
            ConversationMessageViewMapper conversationMessageViewMapper,
            ToolCallAuditMapper toolCallAuditMapper,
            RunStepMetricMapper runStepMetricMapper,
            GraphArtifactStore artifactStore,
            PostgresGraphStore graphStore,
            PostgresCqrsProjector cqrsProjector) {

        public void seedUser(String userId) {
            Timestamp now = Timestamp.from(Instant.now());
            jdbc.update(
                    "INSERT INTO users (id, status, auth_provider, created_at, updated_at)"
                            + " VALUES (?, 'active', 'mock', ?, ?) ON CONFLICT (id) DO NOTHING",
                    userId,
                    now,
                    now);
        }

        public void seedGraphVersion(CompiledGraph graph, String userId) {
            String graphId = "g_" + graph.graphVersionId();
            GraphDefinitionEntity def = new GraphDefinitionEntity();
            def.setId(graphId);
            def.setSlug("slug_" + graph.graphVersionId());
            def.setName(graph.graphVersionId());
            def.setKind(GraphKind.CODE);
            def.setCreatedBy(userId);
            def.setCreatedAt(Instant.now());
            def.setUpdatedAt(Instant.now());
            graphDefinitionMapper.insert(def);

            GraphVersionEntity ver = new GraphVersionEntity();
            ver.setId(graph.graphVersionId());
            ver.setGraphId(graphId);
            ver.setVersionNo(1);
            ver.setSpec(new com.athena.graph.declarative.GraphSpecModels.GraphSpec(
                    1, null, null, graph.entryNode(), null, null, null, null, null, null));
            ver.setIrSha256(graph.irSha256());
            ver.setStatus(GraphVersionStatus.PUBLISHED);
            ver.setCreatedBy(userId);
            ver.setPublishedAt(Instant.now());
            ver.setCreatedAt(Instant.now());
            graphVersionMapper.insert(ver);

            jdbc.update(
                    "UPDATE graph_definitions SET active_version_id = ? WHERE id = ?",
                    ver.getId(),
                    graphId);
            graphRegistry.register(graph);
            graphVersionResolver.registerCodeGraph(graph);
        }

        public record ThreadSeed(String threadId, String branchId) {}

        public ThreadSeed seedThreadAndBranch(String ownerId, String graphVersionId) {
            String threadId = Ids.newId("th");
            String branchId = Ids.newId("br");
            Instant now = Instant.now();
            tx.executeWithoutResult(
                    status -> {
                        ThreadEntity thread = new ThreadEntity();
                        thread.setId(threadId);
                        thread.setOwnerId(ownerId);
                        thread.setDefaultGraphVersionId(graphVersionId);
                        thread.setCreatedAt(now);
                        thread.setUpdatedAt(now);
                        threadMapper.insert(thread);

                        ThreadBranchEntity branch = new ThreadBranchEntity();
                        branch.setId(branchId);
                        branch.setThreadId(threadId);
                        branch.setName("main");
                        branch.setStatus(ThreadBranchStatus.ACTIVE);
                        branch.setCreatedAt(now);
                        branch.setUpdatedAt(now);
                        threadBranchMapper.insert(branch);

                        jdbc.update(
                                "UPDATE threads SET active_branch_id = ? WHERE id = ?",
                                branchId,
                                threadId);
                    });
            return new ThreadSeed(threadId, branchId);
        }

        public GraphRunEntity enqueueRun(
                String threadId,
                String branchId,
                String graphVersionId,
                GraphRunTriggerType triggerType,
                String startCheckpointId,
                Map<String, Object> triggerPayload,
                int maxAttempts) {
            GraphRunEntity run = new GraphRunEntity();
            run.setId(Ids.newId("gr"));
            run.setThreadId(threadId);
            run.setBranchId(branchId);
            run.setGraphVersionId(graphVersionId);
            run.setTriggerType(triggerType);
            run.setTriggerPayload(triggerPayload == null ? Map.of() : triggerPayload);
            run.setStartCheckpointId(startCheckpointId);
            run.setStatus(GraphRunStatus.QUEUED);
            run.setExecutionEpoch(0L);
            run.setMaxAttempts(maxAttempts);
            run.setUsage(com.athena.graph.checkpoint.model.GraphRunUsage.EMPTY);
            run.setQueuedAt(Instant.now());
            run.setCreatedAt(Instant.now());
            run.setUpdatedAt(Instant.now());
            graphRunMapper.insert(run);
            return run;
        }
    }

    public static void withIsolatedSchema(String prefix, ThrowingConsumer<GraphTestContext> action)
            throws Exception {
        withIsolatedSchema(prefix, GraphWorkerProperties.defaults(), action);
    }

    public static void withIsolatedSchema(
            String prefix, GraphWorkerProperties workerProps, ThrowingConsumer<GraphTestContext> action)
            throws Exception {
        YamlPropertiesFactoryBean yaml = new YamlPropertiesFactoryBean();
        yaml.setResources(new ClassPathResource("application.yml"));
        Properties defaults = Objects.requireNonNull(yaml.getObject());
        StandardEnvironment env = new StandardEnvironment();
        String url = env.resolvePlaceholders(defaults.getProperty("spring.datasource.url"));
        String user = env.resolvePlaceholders(defaults.getProperty("spring.datasource.username"));
        String pass = env.resolvePlaceholders(defaults.getProperty("spring.datasource.password"));

        if (!ensurePostgresReachable(url, user, pass)) {
            return;
        }

        DriverManagerDataSource adminDs = new DriverManagerDataSource(url, user, pass);
        JdbcTemplate adminJdbc = new JdbcTemplate(adminDs);
        String schema = prefix + "_" + UUID.randomUUID().toString().replace("-", "");
        adminJdbc.execute("CREATE SCHEMA " + schema);
        try {
            String sep = url.contains("?") ? "&" : "?";
            DriverManagerDataSource ds =
                    new DriverManagerDataSource(
                            url + sep + "currentSchema=" + schema + ",public", user, pass);
            Flyway.configure()
                    .dataSource(ds)
                    .schemas(schema)
                    .defaultSchema(schema)
                    .locations("classpath:db/migration")
                    .load()
                    .migrate();

            JdbcTemplate jdbc = new JdbcTemplate(ds);
            TransactionTemplate tx = new TransactionTemplate(new DataSourceTransactionManager(ds));
            SqlSessionTemplate sqlSession = createSqlSession(ds);
            StateCodecRegistry codecRegistry = new StateCodecRegistry();

            GraphDefinitionMapper graphDefinitionMapper =
                    sqlSession.getMapper(GraphDefinitionMapper.class);
            GraphVersionMapper graphVersionMapper = sqlSession.getMapper(GraphVersionMapper.class);
            ThreadMapper threadMapper = sqlSession.getMapper(ThreadMapper.class);
            ThreadBranchMapper threadBranchMapper = sqlSession.getMapper(ThreadBranchMapper.class);
            GraphRunMapper graphRunMapper = sqlSession.getMapper(GraphRunMapper.class);
            CheckpointMapper checkpointMapper = sqlSession.getMapper(CheckpointMapper.class);
            CheckpointBlobMapper checkpointBlobMapper =
                    sqlSession.getMapper(CheckpointBlobMapper.class);
            CheckpointWriteMapper checkpointWriteMapper =
                    sqlSession.getMapper(CheckpointWriteMapper.class);
            GraphArtifactMapper graphArtifactMapper =
                    sqlSession.getMapper(GraphArtifactMapper.class);
            InterruptTicketMapper interruptTicketMapper =
                    sqlSession.getMapper(InterruptTicketMapper.class);
            ToolEffectLedgerMapper toolEffectLedgerMapper =
                    sqlSession.getMapper(ToolEffectLedgerMapper.class);
            GraphStoreItemMapper graphStoreItemMapper =
                    sqlSession.getMapper(GraphStoreItemMapper.class);
            ConversationMessageViewMapper conversationMessageViewMapper =
                    sqlSession.getMapper(ConversationMessageViewMapper.class);
            ToolCallAuditMapper toolCallAuditMapper =
                    sqlSession.getMapper(ToolCallAuditMapper.class);
            RunStepMetricMapper runStepMetricMapper =
                    sqlSession.getMapper(RunStepMetricMapper.class);

            GraphArtifactStore artifactStore = new GraphArtifactStore(graphArtifactMapper, null);
            PostgresGraphStore graphStore =
                    new PostgresGraphStore(graphStoreItemMapper, GraphStoreVectorIndex.NOOP);
            PostgresCqrsProjector cqrsProjector =
                    new PostgresCqrsProjector(
                            conversationMessageViewMapper,
                            toolCallAuditMapper,
                            runStepMetricMapper,
                            threadBranchMapper);

            LeasedCheckpointStore checkpointer =
                    new LeasedCheckpointStore(
                            graphRunMapper,
                            threadBranchMapper,
                            checkpointMapper,
                            checkpointBlobMapper,
                            checkpointWriteMapper,
                            interruptTicketMapper,
                            tx,
                            codecRegistry,
                            cqrsProjector,
                            threadMapper,
                            new InterruptRoutingResolver(null, null, null));
            DefaultPregelRunner runner = new DefaultPregelRunner(workerProps);
            GraphRegistry registry = new GraphRegistry();
            GraphVersionResolver graphVersionResolver = new GraphVersionResolver(
                    graphVersionMapper,
                    new CelExpressionEngine(),
                    new DeclarativeNodeActionRegistry(List.of()));
            AthenaToolPipelineFactory pipelineFactory =
                    new AthenaToolPipelineFactory(null, null, null, artifactStore);
            AthenaGraphRunRuntimeFactory runtimeFactory = new AthenaGraphRunRuntimeFactory(
                    null,
                    null,
                    null,
                    pipelineFactory,
                    artifactStore,
                    toolEffectLedgerMapper,
                    null,
                    RunWorkerProperties.defaults(),
                    null,
                    graphVersionResolver,
                    null,
                    null,
                    null,
                    null,
                    null,
                    graphVersionMapper,
                    graphDefinitionMapper);
            GraphExecutionControlRegistry controlRegistry = new GraphExecutionControlRegistry();
            GraphRunScheduler scheduler =
                    new GraphRunScheduler(
                            graphRunMapper,
                            checkpointer,
                            runner,
                            controlRegistry,
                            workerProps,
                            graphStore,
                            artifactStore,
                            runtimeFactory);

            action.accept(
                    new GraphTestContext(
                            jdbc,
                            tx,
                            codecRegistry,
                            graphDefinitionMapper,
                            graphVersionMapper,
                            threadMapper,
                            threadBranchMapper,
                            graphRunMapper,
                            checkpointMapper,
                            checkpointBlobMapper,
                            checkpointWriteMapper,
                            graphArtifactMapper,
                            interruptTicketMapper,
                            toolEffectLedgerMapper,
                            checkpointer,
                            runner,
                            registry,
                            graphVersionResolver,
                            controlRegistry,
                            scheduler,
                            graphStoreItemMapper,
                            conversationMessageViewMapper,
                            toolCallAuditMapper,
                            runStepMetricMapper,
                            artifactStore,
                            graphStore,
                            cqrsProjector));
        } finally {
            adminJdbc.execute("DROP SCHEMA IF EXISTS " + schema + " CASCADE");
        }
    }

    private static SqlSessionTemplate createSqlSession(DriverManagerDataSource ds) throws Exception {
        MybatisConfiguration configuration = new MybatisConfiguration();
        configuration.setMapUnderscoreToCamelCase(true);
        configuration.setDefaultEnumTypeHandler(MybatisEnumTypeHandler.class);
        TypeHandlerRegistry registry = configuration.getTypeHandlerRegistry();
        registry.register(JsonbMapTypeHandler.class);
        registry.register(StringArrayTypeHandler.class);
        registry.register(JsonbListMapTypeHandler.class);
        registry.register(ChannelVersionsTypeHandler.class);
        registry.register(VersionsSeenTypeHandler.class);
        registry.register(NextFrontierTypeHandler.class);

        configuration.addMapper(GraphDefinitionMapper.class);
        configuration.addMapper(GraphVersionMapper.class);
        configuration.addMapper(ThreadMapper.class);
        configuration.addMapper(ThreadBranchMapper.class);
        configuration.addMapper(GraphRunMapper.class);
        configuration.addMapper(CheckpointMapper.class);
        configuration.addMapper(CheckpointBlobMapper.class);
        configuration.addMapper(CheckpointWriteMapper.class);
        configuration.addMapper(GraphArtifactMapper.class);
        configuration.addMapper(InterruptTicketMapper.class);
        configuration.addMapper(ToolEffectLedgerMapper.class);
        configuration.addMapper(GraphStoreItemMapper.class);
        configuration.addMapper(ConversationMessageViewMapper.class);
        configuration.addMapper(ToolCallAuditMapper.class);
        configuration.addMapper(RunStepMetricMapper.class);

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

    private static boolean ensurePostgresReachable(String url, String user, String pass) {
        Properties props = new Properties();
        props.setProperty("user", user);
        props.setProperty("password", pass);
        props.setProperty("connectTimeout", "2");
        props.setProperty("loginTimeout", "2");
        try (Connection ignored = DriverManager.getConnection(url, props)) {
            return true;
        } catch (SQLException e) {
            if (Boolean.parseBoolean(System.getProperty(REQUIRE_POSTGRES_PROPERTY))
                    || "true".equalsIgnoreCase(System.getenv(REQUIRE_POSTGRES_ENV))
                    || "true".equalsIgnoreCase(System.getenv("CI"))) {
                fail("PostgreSQL unavailable (" + url + "): " + e.getMessage(), e);
            }
            Assumptions.assumeTrue(false, "PostgreSQL unavailable: " + e.getMessage());
            return false;
        }
    }
}
