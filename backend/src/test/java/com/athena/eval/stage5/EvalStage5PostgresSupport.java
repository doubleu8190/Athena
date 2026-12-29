package com.athena.eval.stage5;

import com.athena.common.ThrowingConsumer;
import static org.junit.jupiter.api.Assertions.fail;

import com.athena.config.typehandler.JsonbListMapTypeHandler;
import com.athena.config.typehandler.JsonbMapTypeHandler;
import com.athena.config.typehandler.StringArrayTypeHandler;
import com.athena.config.typehandler.StringListJsonbTypeHandler;
import com.athena.eval.mapper.EvalCaseDraftMapper;
import com.athena.eval.mapper.EvalCheckpointSnapshotMapper;
import com.athena.eval.mapper.EvalDatasetMapper;
import com.athena.eval.mapper.EvalDatasetVersionMapper;
import com.athena.eval.mapper.EvalExperimentMapper;
import com.athena.eval.mapper.EvalExperimentVariantMapper;
import com.athena.eval.mapper.EvalGraderResultMapper;
import com.athena.eval.mapper.EvalRunMapper;
import com.athena.eval.mapper.EvalTrialMapper;
import com.athena.eval.mapper.EvalVersionCaseMapper;
import com.athena.eval.typehandler.EvalTurnListTypeHandler;
import com.athena.eval.typehandler.GraderSpecListTypeHandler;
import com.athena.eval.typehandler.ToolMockRuleListTypeHandler;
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
import com.athena.graph.checkpoint.typehandler.ChannelVersionsTypeHandler;
import com.athena.graph.checkpoint.typehandler.NextFrontierTypeHandler;
import com.athena.graph.checkpoint.typehandler.VersionsSeenTypeHandler;
import com.athena.graph.projection.ConversationMessageViewMapper;
import com.athena.graph.projection.RunStepMetricMapper;
import com.athena.graph.projection.ToolCallAuditMapper;
import com.athena.llm.mapper.LlmDefaultModelProfileMapper;
import com.athena.llm.mapper.LlmModelProfileVersionMapper;
import com.athena.llm.mapper.LlmProviderMapper;
import com.athena.run.mapper.RunRequestMapper;
import com.athena.session.mapper.SessionMapper;
import com.athena.systemprompt.mapper.SystemPromptSettingMapper;
import com.athena.tool.pipeline.ToolEffectLedgerMapper;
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

final class EvalStage5PostgresSupport {

    private EvalStage5PostgresSupport() {
    }

record Context(
            JdbcTemplate jdbc,
            TransactionTemplate tx,
            SqlSessionTemplate sqlSession) {

        void seedUser(String userId) {
            Timestamp now = Timestamp.from(Instant.now());
            jdbc.update(
                    "INSERT INTO users (id, status, auth_provider, role, created_at, updated_at) "
                            + "VALUES (?, 'active', 'mock', 'super_admin', ?, ?) ON CONFLICT (id) DO NOTHING",
                    userId,
                    now,
                    now);
        }

        void seedSession(String sessionId, String ownerId) {
            Timestamp now = Timestamp.from(Instant.now());
            jdbc.update(
                    "INSERT INTO sessions (id, owner_id, title, origin, created_at, updated_at) "
                            + "VALUES (?, ?, 'stage5 test', 'user', ?, ?) ON CONFLICT (id) DO NOTHING",
                    sessionId,
                    ownerId,
                    now,
                    now);
        }

        void seedGraphRun(String runId, String threadId, String branchId, String sessionId, String ownerId, String graphVersionId) {
            Timestamp now = Timestamp.from(Instant.now());
            jdbc.update(
                    "INSERT INTO graph_runs (id, thread_id, branch_id, session_id, owner_id, graph_version_id, "
                            + "trigger_type, trigger_payload, status, execution_epoch, max_attempts, "
                            + "queued_at, created_at, updated_at) "
                            + "VALUES (?, ?, ?, ?, ?, ?, 'USER_MESSAGE', '{}'::jsonb, 'COMPLETED', 1, 1, ?, ?, ?) "
                            + "ON CONFLICT (id) DO NOTHING",
                    runId,
                    threadId,
                    branchId,
                    sessionId,
                    ownerId,
                    graphVersionId,
                    now,
                    now,
                    now);
        }

        <T> T mapper(Class<T> type) {
            return sqlSession.getMapper(type);
        }
    }

    static void withIsolatedSchema(String prefix, ThrowingConsumer<Context> action) throws Exception {
        YamlPropertiesFactoryBean yaml = new YamlPropertiesFactoryBean();
        yaml.setResources(new ClassPathResource("application.yml"));
        Properties defaults = Objects.requireNonNull(yaml.getObject());
        StandardEnvironment env = new StandardEnvironment();
        String url = env.resolvePlaceholders(defaults.getProperty("spring.datasource.url"));
        String user = env.resolvePlaceholders(defaults.getProperty("spring.datasource.username"));
        String pass = env.resolvePlaceholders(defaults.getProperty("spring.datasource.password"));

        if (!ensureReachable(url, user, pass)) {
            return;
        }

        DriverManagerDataSource adminDs = new DriverManagerDataSource(url, user, pass);
        JdbcTemplate adminJdbc = new JdbcTemplate(adminDs);
        String schema = prefix + "_" + UUID.randomUUID().toString().replace("-", "");
        adminJdbc.execute("CREATE SCHEMA " + schema);
        try {
            String sep = url.contains("?") ? "&" : "?";
            DriverManagerDataSource ds = new DriverManagerDataSource(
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
            action.accept(new Context(jdbc, tx, sqlSession));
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
        registry.register(JsonbListMapTypeHandler.class);
        registry.register(StringArrayTypeHandler.class);
        registry.register(StringListJsonbTypeHandler.class);
        registry.register(ChannelVersionsTypeHandler.class);
        registry.register(VersionsSeenTypeHandler.class);
        registry.register(NextFrontierTypeHandler.class);
        registry.register(EvalTurnListTypeHandler.class);
        registry.register(GraderSpecListTypeHandler.class);
        registry.register(ToolMockRuleListTypeHandler.class);

        configuration.addMapper(SessionMapper.class);
        configuration.addMapper(SystemPromptSettingMapper.class);
        configuration.addMapper(RunRequestMapper.class);
        configuration.addMapper(LlmProviderMapper.class);
        configuration.addMapper(LlmModelProfileVersionMapper.class);
        configuration.addMapper(LlmDefaultModelProfileMapper.class);
        configuration.addMapper(ToolEffectLedgerMapper.class);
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
        configuration.addMapper(ConversationMessageViewMapper.class);
        configuration.addMapper(ToolCallAuditMapper.class);
        configuration.addMapper(RunStepMetricMapper.class);
        configuration.addMapper(EvalCheckpointSnapshotMapper.class);
        configuration.addMapper(EvalExperimentMapper.class);
        configuration.addMapper(EvalExperimentVariantMapper.class);
        configuration.addMapper(EvalDatasetMapper.class);
        configuration.addMapper(EvalDatasetVersionMapper.class);
        configuration.addMapper(EvalVersionCaseMapper.class);
        configuration.addMapper(EvalCaseDraftMapper.class);
        configuration.addMapper(EvalRunMapper.class);
        configuration.addMapper(EvalTrialMapper.class);
        configuration.addMapper(EvalGraderResultMapper.class);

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

    private static boolean ensureReachable(String url, String user, String pass) {
        Properties props = new Properties();
        props.setProperty("user", user);
        props.setProperty("password", pass);
        props.setProperty("connectTimeout", "2");
        props.setProperty("loginTimeout", "2");
        try (Connection ignored = DriverManager.getConnection(url, props)) {
            return true;
        } catch (SQLException e) {
            if ("true".equalsIgnoreCase(System.getenv("CI"))) {
                fail("PostgreSQL unavailable: " + e.getMessage(), e);
            }
            Assumptions.assumeTrue(false, "PostgreSQL unavailable: " + e.getMessage());
            return false;
        }
    }
}
