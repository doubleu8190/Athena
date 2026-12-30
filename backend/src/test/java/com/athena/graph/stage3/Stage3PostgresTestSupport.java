package com.athena.graph.stage3;

import static org.junit.jupiter.api.Assertions.fail;

import com.athena.common.ThrowingConsumer;
import com.athena.config.properties.GraphWorkerProperties;
import com.athena.config.typehandler.JsonbListMapTypeHandler;
import com.athena.config.typehandler.JsonbMapTypeHandler;
import com.athena.config.typehandler.StringArrayTypeHandler;
import com.athena.conversation.projection.PostgresCqrsProjector;
import com.athena.session.mapper.SessionMapper;
import com.athena.session.service.SessionAccessService;
import com.athena.graph.checkpoint.LeasedCheckpointStore;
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
import com.athena.graph.core.StateCodecRegistry;
import com.athena.graph.projection.ConversationMessageViewMapper;
import com.athena.graph.projection.RunStepMetricMapper;
import com.athena.graph.projection.ToolCallAuditMapper;
import com.athena.graph.runtime.DefaultPregelRunner;
import com.athena.graph.timetravel.TimeTravelService;
import com.athena.org.mapper.DepartmentMapper;
import com.athena.org.mapper.DeptAdminScopeMapper;
import com.athena.org.mapper.UserDepartmentMapper;
import com.athena.org.mapper.UserMapper;
import com.athena.run.service.RunService;
import com.baomidou.mybatisplus.annotation.DbType;
import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.config.GlobalConfig;
import com.baomidou.mybatisplus.core.handlers.MybatisEnumTypeHandler;
import com.baomidou.mybatisplus.extension.plugins.MybatisPlusInterceptor;
import com.baomidou.mybatisplus.extension.plugins.inner.PaginationInnerInterceptor;
import com.baomidou.mybatisplus.extension.spring.MybatisSqlSessionFactoryBean;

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

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.util.Objects;
import java.util.Properties;
import java.util.UUID;

final class Stage3PostgresTestSupport {

    private Stage3PostgresTestSupport() {}

    record Context(
            JdbcTemplate jdbc,
            TransactionTemplate tx,
            ThreadMapper threadMapper,
            ThreadBranchMapper threadBranchMapper,
            GraphRunMapper graphRunMapper,
            CheckpointMapper checkpointMapper,
            CheckpointBlobMapper checkpointBlobMapper,
            InterruptTicketMapper interruptTicketMapper,
            ConversationMessageViewMapper messageViewMapper,
            ToolCallAuditMapper toolCallAuditMapper,
            RunStepMetricMapper runStepMetricMapper,
            UserMapper userMapper,
            DepartmentMapper departmentMapper,
            UserDepartmentMapper userDepartmentMapper,
            DeptAdminScopeMapper deptAdminScopeMapper,
            LeasedCheckpointStore checkpointer,
            PostgresCqrsProjector cqrsProjector,
            DefaultPregelRunner runner,
            RunService runService,
            TimeTravelService timeTravelService,
            java.util.List<java.util.Map<String, String>> publishedInterruptEvents) {

        void seedUser(String userId, String role) {
            Timestamp now = Timestamp.from(Instant.now());
            jdbc.update(
                    "INSERT INTO users (id, status, role, auth_provider, created_at, updated_at)"
                            + " VALUES (?, 'active', ?, 'mock', ?, ?) ON CONFLICT (id) DO NOTHING",
                    userId,
                    role,
                    now,
                    now);
        }

        void seedDepartment(String deptId, String parentId, String name, String path) {
            Timestamp now = Timestamp.from(Instant.now());
            jdbc.update(
                    "INSERT INTO departments (id, external_id, parent_id, name, path, sort_order,"
                        + " status, created_at, updated_at) VALUES (?, ?, ?, ?, ?, 0, 'active', ?,"
                        + " ?)",
                    deptId,
                    deptId,
                    parentId,
                    name,
                    path,
                    now,
                    now);
        }

        void assignUserDept(String userId, String deptId) {
            jdbc.update(
                    "INSERT INTO user_departments (user_id, department_id, primary_department)"
                            + " VALUES (?, ?, true)",
                    userId,
                    deptId);
        }

        void assignDeptAdmin(String userId, String deptId) {
            Timestamp now = Timestamp.from(Instant.now());
            jdbc.update(
                    "INSERT INTO dept_admin_scopes (user_id, department_id, include_subdepartments,"
                        + " created_at) VALUES (?, ?, true, ?)",
                    userId,
                    deptId,
                    now);
        }

        void seedSessionAndThread(String sessionId, String threadId, String branchId, String ownerId) {
            Timestamp now = Timestamp.from(Instant.now());
            jdbc.update(
                    "INSERT INTO sessions (id, owner_id, title, origin, status, created_at,"
                        + " updated_at) VALUES (?, ?, 'test', 'user', 'active', ?, ?) ON CONFLICT"
                        + " (id) DO NOTHING",
                    sessionId,
                    ownerId,
                    now,
                    now);
            jdbc.update(
                    "INSERT INTO threads (id, session_id, owner_id, default_graph_version_id,"
                        + " created_at, updated_at) VALUES (?, ?, ?, 'gv_athena_conversation_v1',"
                        + " ?, ?)",
                    threadId,
                    sessionId,
                    ownerId,
                    now,
                    now);
            jdbc.update(
                    "INSERT INTO thread_branches (id, thread_id, name, fork_reason, status,"
                        + " created_at, updated_at) VALUES (?, ?, 'main', 'ROOT', 'ACTIVE', ?, ?)",
                    branchId,
                    threadId,
                    now,
                    now);
            jdbc.update("UPDATE threads SET active_branch_id = ? WHERE id = ?", branchId, threadId);
        }

        void seedThreadAndRootBranch(String threadId, String branchId, String ownerId) {
            Timestamp now = Timestamp.from(Instant.now());
            jdbc.update(
                    "INSERT INTO threads (id, owner_id, default_graph_version_id, created_at,"
                        + " updated_at) VALUES (?, ?, 'gv_athena_conversation_v1', ?, ?)",
                    threadId,
                    ownerId,
                    now,
                    now);
            jdbc.update(
                    "INSERT INTO thread_branches (id, thread_id, name, fork_reason, status,"
                        + " created_at, updated_at) VALUES (?, ?, 'main', 'ROOT', 'ACTIVE', ?, ?)",
                    branchId,
                    threadId,
                    now,
                    now);
            jdbc.update("UPDATE threads SET active_branch_id = ? WHERE id = ?", branchId, threadId);
        }
    }

    static void withIsolatedSchema(String prefix, ThrowingConsumer<Context> action)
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

            ThreadMapper threadMapper = sqlSession.getMapper(ThreadMapper.class);
            ThreadBranchMapper threadBranchMapper = sqlSession.getMapper(ThreadBranchMapper.class);
            GraphRunMapper graphRunMapper = sqlSession.getMapper(GraphRunMapper.class);
            CheckpointMapper checkpointMapper = sqlSession.getMapper(CheckpointMapper.class);
            CheckpointBlobMapper checkpointBlobMapper =
                    sqlSession.getMapper(CheckpointBlobMapper.class);
            CheckpointWriteMapper checkpointWriteMapper =
                    sqlSession.getMapper(CheckpointWriteMapper.class);
            InterruptTicketMapper interruptTicketMapper =
                    sqlSession.getMapper(InterruptTicketMapper.class);
            SessionMapper sessionMapper = sqlSession.getMapper(SessionMapper.class);
            ConversationMessageViewMapper messageViewMapper =
                    sqlSession.getMapper(ConversationMessageViewMapper.class);
            ToolCallAuditMapper toolCallAuditMapper =
                    sqlSession.getMapper(ToolCallAuditMapper.class);
            RunStepMetricMapper runStepMetricMapper =
                    sqlSession.getMapper(RunStepMetricMapper.class);
            UserMapper userMapper = sqlSession.getMapper(UserMapper.class);
            DepartmentMapper departmentMapper = sqlSession.getMapper(DepartmentMapper.class);
            UserDepartmentMapper userDepartmentMapper =
                    sqlSession.getMapper(UserDepartmentMapper.class);
            DeptAdminScopeMapper deptAdminScopeMapper =
                    sqlSession.getMapper(DeptAdminScopeMapper.class);

            PostgresCqrsProjector projector =
                    new PostgresCqrsProjector(
                            messageViewMapper,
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
                            new StateCodecRegistry(),
                            projector);
            DefaultPregelRunner runner = new DefaultPregelRunner(GraphWorkerProperties.defaults());
            TimeTravelService timeTravelService =
                    new TimeTravelService(
                            threadMapper,
                            threadBranchMapper,
                            checkpointMapper,
                            checkpointBlobMapper,
                            graphRunMapper,
                            messageViewMapper,
                            null,
                            Clock.systemUTC());
            java.util.List<java.util.Map<String, String>> publishedInterruptEvents =
                    new java.util.concurrent.CopyOnWriteArrayList<>();
            com.athena.graph.core.RunStreamNotifier capturingNotifier =
                    (runId, fields) -> publishedInterruptEvents.add(java.util.Map.copyOf(fields));
            RunService rawRunService =
                    new RunService(
                            new SessionAccessService(sessionMapper),
                            threadMapper,
                            threadBranchMapper,
                            graphRunMapper,
                            interruptTicketMapper,
                            null,
                            null,
                            null,
                            null,
                            null,
                            timeTravelService,
                            null,
                            null,
                            Clock.systemUTC(),
                            capturingNotifier);
            org.springframework.aop.framework.ProxyFactory proxyFactory =
                    new org.springframework.aop.framework.ProxyFactory(rawRunService);
            proxyFactory.setProxyTargetClass(true);
            proxyFactory.addAdvice(
                    new org.springframework.transaction.interceptor.TransactionInterceptor(
                            tx.getTransactionManager(),
                            new org.springframework.transaction.annotation
                                    .AnnotationTransactionAttributeSource()));
            RunService runService = (RunService) proxyFactory.getProxy();

            action.accept(
                    new Context(
                            jdbc,
                            tx,
                            threadMapper,
                            threadBranchMapper,
                            graphRunMapper,
                            checkpointMapper,
                            checkpointBlobMapper,
                            interruptTicketMapper,
                            messageViewMapper,
                            toolCallAuditMapper,
                            runStepMetricMapper,
                            userMapper,
                            departmentMapper,
                            userDepartmentMapper,
                            deptAdminScopeMapper,
                            checkpointer,
                            projector,
                            runner,
                            runService,
                            timeTravelService,
                            publishedInterruptEvents));
        } finally {
            adminJdbc.execute("DROP SCHEMA IF EXISTS " + schema + " CASCADE");
        }
    }

    private static SqlSessionTemplate createSqlSession(DriverManagerDataSource ds)
            throws Exception {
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
        configuration.addMapper(SessionMapper.class);
        configuration.addMapper(ConversationMessageViewMapper.class);
        configuration.addMapper(ToolCallAuditMapper.class);
        configuration.addMapper(RunStepMetricMapper.class);
        configuration.addMapper(UserMapper.class);
        configuration.addMapper(DepartmentMapper.class);
        configuration.addMapper(UserDepartmentMapper.class);
        configuration.addMapper(DeptAdminScopeMapper.class);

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
            if (Boolean.parseBoolean(System.getProperty("athena.test.requirePostgres"))
                    || "true".equalsIgnoreCase(System.getenv("ATHENA_TEST_REQUIRE_POSTGRES"))
                    || "true".equalsIgnoreCase(System.getenv("CI"))) {
                fail("PostgreSQL unavailable (" + url + "): " + e.getMessage(), e);
            }
            Assumptions.assumeTrue(false, "PostgreSQL unavailable: " + e.getMessage());
            return false;
        }
    }
}
