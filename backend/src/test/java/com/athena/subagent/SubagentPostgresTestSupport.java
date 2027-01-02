package com.athena.subagent;

import com.athena.common.ThrowingConsumer;
import static org.junit.jupiter.api.Assertions.fail;

import com.athena.access.enums.GrantTargetType;
import com.athena.access.enums.ResourceType;
import com.athena.access.enums.VisibilityScope;
import com.athena.access.mapper.ResourceVisibilityGrantMapper;
import com.athena.access.service.AccessPolicyService;
import com.athena.graph.declarative.BuiltInGraphBootstrapService;
import com.athena.graph.declarative.BuiltInGraphBootstrapService.BuiltInDeclarativeGraphSpec;
import com.athena.graph.declarative.GraphVersionResolver;
import com.athena.graph.checkpoint.entity.GraphDefinitionEntity;
import com.athena.graph.checkpoint.entity.GraphVersionEntity;
import com.athena.graph.checkpoint.mapper.GraphDefinitionMapper;
import com.athena.graph.checkpoint.mapper.GraphVersionMapper;
import com.athena.graph.declarative.CelExpressionEngine;
import com.athena.graph.declarative.DeclarativeGraphCompiler;
import com.athena.graph.declarative.GraphReferenceLookup;
import com.athena.graph.nodes.DeclarativeNodeActionRegistry;
import com.athena.graph.core.CompiledGraph;
import com.athena.llm.mapper.LlmModelProfileVersionMapper;
import com.athena.org.enums.DepartmentStatus;
import com.athena.org.mapper.DepartmentMapper;
import com.athena.org.mapper.DeptAdminScopeMapper;
import com.athena.org.mapper.UserDepartmentMapper;
import com.athena.org.mapper.UserMapper;
import com.athena.security.enums.AuthProvider;
import com.athena.security.enums.UserRole;
import com.athena.security.enums.UserStatus;
import com.athena.security.model.AuthContext;
import com.athena.security.model.AuthUser;
import com.athena.subagent.controller.SubagentController;
import com.athena.subagent.mapper.SubagentMapper;
import com.athena.subagent.service.SubagentService;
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
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Objects;
import java.util.Properties;
import java.util.UUID;
import javax.sql.DataSource;
import org.apache.ibatis.session.SqlSessionFactory;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Assumptions;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.beans.factory.config.YamlPropertiesFactoryBean;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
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

/**
 * Subagent 模块真实 PostgreSQL + Spring 事务代理集成测试支撑类。
 */
public final class SubagentPostgresTestSupport {

    public static final Instant DEFAULT_NOW = Instant.parse("2026-12-06T10:00:00Z");

    private static final String REQUIRE_POSTGRES_PROPERTY = "athena.it.require-postgres";
    private static final String REQUIRE_POSTGRES_ENV = "ATHENA_IT_REQUIRE_POSTGRES";

    private SubagentPostgresTestSupport() {}

    public record PgSubagentContext(
            JdbcTemplate jdbc,
            SubagentService subagentService,
            SubagentController subagentController,
            SubagentMapper subagentMapper,
            AccessPolicyService accessPolicyService,
            ResourceVisibilityGrantMapper grantMapper,
            BuiltInGraphBootstrapService graphBootstrapService,
            GraphVersionResolver graphVersionResolver) {}

    @Configuration
    @EnableTransactionManagement(proxyTargetClass = true)
    static class SubagentTestSpringConfig {

        @Bean
        PlatformTransactionManager transactionManager(DataSource dataSource) {
            return new DataSourceTransactionManager(dataSource);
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
                    new com.athena.org.service.UserLookupService(userMapper),
                    departmentMapper,
                    userDepartmentMapper,
                    deptAdminScopeMapper,
                    grantMapper,
                    clock);
        }

        @Bean
        GraphVersionResolver graphVersionResolver(GraphVersionMapper graphVersionMapper) {
            DeclarativeNodeActionRegistry registry =
                    new DeclarativeNodeActionRegistry(java.util.List.of());
            return new GraphVersionResolver(
                    graphVersionMapper, new CelExpressionEngine(), registry);
        }

        @Bean
        BuiltInGraphBootstrapService builtInGraphBootstrapService(
                GraphDefinitionMapper graphDefinitionMapper,
                GraphVersionMapper graphVersionMapper) {
            return new BuiltInGraphBootstrapService(graphDefinitionMapper, graphVersionMapper);
        }

        @Bean
        SubagentService subagentService(
                SubagentMapper subagentMapper,
                LlmModelProfileVersionMapper modelProfileMapper,
                AccessPolicyService accessPolicyService,
                GraphVersionResolver graphVersionResolver) {
            return new SubagentService(
                    subagentMapper, modelProfileMapper, accessPolicyService, graphVersionResolver);
        }

        @Bean
        SubagentController subagentController(SubagentService subagentService) {
            return new SubagentController(subagentService);
        }
    }

    public static void withIsolatedSchema(String prefix, ThrowingConsumer<PgSubagentContext> action) throws Exception {
        YamlPropertiesFactoryBean yaml = new YamlPropertiesFactoryBean();
        yaml.setResources(new ClassPathResource("application.yml"));
        Properties defaults = Objects.requireNonNull(yaml.getObject());
        StandardEnvironment env = new StandardEnvironment();
        String baseUrl = env.resolvePlaceholders(defaults.getProperty("spring.datasource.url"));
        String user = env.resolvePlaceholders(defaults.getProperty("spring.datasource.username"));
        String pass = env.resolvePlaceholders(defaults.getProperty("spring.datasource.password"));

        if (!ensurePostgresReachable(baseUrl, user, pass)) {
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
            configuration.addMapper(UserMapper.class);
            configuration.addMapper(DepartmentMapper.class);
            configuration.addMapper(UserDepartmentMapper.class);
            configuration.addMapper(DeptAdminScopeMapper.class);
            configuration.addMapper(ResourceVisibilityGrantMapper.class);
            configuration.addMapper(SubagentMapper.class);
            configuration.addMapper(LlmModelProfileVersionMapper.class);
            configuration.addMapper(GraphDefinitionMapper.class);
            configuration.addMapper(GraphVersionMapper.class);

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
            Clock fixedClock = Clock.fixed(DEFAULT_NOW, ZoneOffset.UTC);

            try (AnnotationConfigApplicationContext appCtx =
                    new AnnotationConfigApplicationContext()) {
                appCtx.registerBean(DataSource.class, () -> ds);
                appCtx.registerBean(Clock.class, () -> fixedClock);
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
                        SubagentMapper.class, () -> sqlSession.getMapper(SubagentMapper.class));
                appCtx.registerBean(
                        LlmModelProfileVersionMapper.class,
                        () -> sqlSession.getMapper(LlmModelProfileVersionMapper.class));
                appCtx.registerBean(
                        GraphDefinitionMapper.class,
                        () -> sqlSession.getMapper(GraphDefinitionMapper.class));
                appCtx.registerBean(
                        GraphVersionMapper.class,
                        () -> sqlSession.getMapper(GraphVersionMapper.class));
                appCtx.register(SubagentTestSpringConfig.class);
                appCtx.refresh();

                BuiltInGraphBootstrapService bootstrapService =
                        appCtx.getBean(BuiltInGraphBootstrapService.class);
                var ragSpec =
                        com.athena.knowledge.nodes.BuiltInRagGraphBootstrap
                                .defaultCorrectiveRagSpec(
                                        com.athena.config.TestProperties.ragExecution());
                bootstrapService.ensureBuiltInDeclarativeGraph(
                        new BuiltInDeclarativeGraphSpec(
                                com.athena.knowledge.nodes.BuiltInRagGraphBootstrap.RAG_GRAPH_ID,
                                com.athena.knowledge.nodes.BuiltInRagGraphBootstrap.RAG_GRAPH_SLUG,
                                "Corrective RAG 默认检索图",
                                "Built-in test graph",
                                com.athena.knowledge.nodes.BuiltInRagGraphBootstrap
                                        .RAG_GRAPH_VERSION_ID,
                                ragSpec,
                                "test_sha256",
                                "init",
                                java.util.Map.of()));

                PgSubagentContext ctx =
                        new PgSubagentContext(
                                jdbc,
                                appCtx.getBean(SubagentService.class),
                                appCtx.getBean(SubagentController.class),
                                appCtx.getBean(SubagentMapper.class),
                                appCtx.getBean(AccessPolicyService.class),
                                appCtx.getBean(ResourceVisibilityGrantMapper.class),
                                bootstrapService,
                                appCtx.getBean(GraphVersionResolver.class));
                action.accept(ctx);
            }
        } finally {
            adminJdbc.execute("DROP SCHEMA IF EXISTS " + schema + " CASCADE");
        }
    }

    public static MockMvc buildMockMvc(SubagentController controller) {
        ObjectMapper mapper = new ObjectMapper();
        mapper.findAndRegisterModules();
        mapper.setPropertyNamingStrategy(PropertyNamingStrategies.SNAKE_CASE);
        mapper.disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
        return MockMvcBuilders.standaloneSetup(controller)
                .setControllerAdvice(new GlobalExceptionHandler())
                .setMessageConverters(new MappingJackson2HttpMessageConverter(mapper))
                .build();
    }

    public static AuthContext authContext(String userId, String email, UserRole role) {
        return new AuthContext(
                new AuthUser(
                        userId,
                        email,
                        userId,
                        UserStatus.ACTIVE,
                        role,
                        AuthProvider.LOCAL,
                        null,
                        null,
                        DEFAULT_NOW,
                        DEFAULT_NOW),
                "sess_" + userId);
    }

    public static void seedUser(
            JdbcTemplate jdbc, String id, String email, UserRole role, Instant now) {
        jdbc.update(
                "INSERT INTO users (id, email, password_hash, display_name, status, role,"
                        + " auth_provider, created_at, updated_at) "
                        + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)",
                id,
                email,
                "argon2id_test_placeholder",
                id,
                UserStatus.ACTIVE.value(),
                role.value(),
                AuthProvider.LOCAL.value(),
                Timestamp.from(now),
                Timestamp.from(now));
    }

    public static void seedDepartment(
            JdbcTemplate jdbc,
            String id,
            String externalId,
            String name,
            String path,
            Instant now) {
        jdbc.update(
                "INSERT INTO departments (id, external_id, name, path, sort_order, status,"
                        + " created_at, updated_at) "
                        + "VALUES (?, ?, ?, ?, 0, ?, ?, ?)",
                id,
                externalId,
                name,
                path,
                DepartmentStatus.ACTIVE.value(),
                Timestamp.from(now),
                Timestamp.from(now));
    }

    public static void seedUserDepartment(
            JdbcTemplate jdbc, String userId, String departmentId, boolean primary) {
        jdbc.update(
                "INSERT INTO user_departments (user_id, department_id, primary_department)"
                        + " VALUES (?, ?, ?)",
                userId,
                departmentId,
                primary);
    }

    public static void seedDeptAdminScope(
            JdbcTemplate jdbc,
            String userId,
            String departmentId,
            boolean includeSubdepartments,
            String grantedBy,
            Instant now) {
        jdbc.update(
                "INSERT INTO dept_admin_scopes (user_id, department_id, include_subdepartments,"
                        + " granted_by, created_at) "
                        + "VALUES (?, ?, ?, ?, ?)",
                userId,
                departmentId,
                includeSubdepartments,
                grantedBy,
                Timestamp.from(now));
    }

    public static void seedModelProfile(
            JdbcTemplate jdbc, String id, String name, Instant now) {
        jdbc.update(
                "INSERT INTO llm_providers (id, name, driver_key, base_url, api_key_ciphertext,"
                        + " api_key_nonce, api_key_encryption_key_version, enabled, created_at, updated_at)"
                        + " VALUES (?, 'Test Provider', 'standard_openai', 'https://llm.local/v1',"
                        + " ?::bytea, ?::bytea, 1, true, ?, ?) ON CONFLICT (id) DO NOTHING",
                "llmprov_" + id,
                new byte[] { 1 },
                new byte[] { 2 },
                Timestamp.from(now),
                Timestamp.from(now));
        jdbc.update(
                "INSERT INTO llm_model_profile_versions (id, provider_id, name, protocol, base_url, model,"
                        + " context_window_tokens, tokenizer_encoding, max_output_tokens,"
                        + " request_timeout_seconds, execution_timeout_seconds, max_concurrency,"
                        + " created_at, updated_at) "
                        + "VALUES (?, ?, ?, 'chat_completions', 'https://llm.local/v1', 'gpt-4o',"
                        + " 128000, 'o200k_base', 4096, 60, 120, 4, ?, ?)",
                id,
                "llmprov_" + id,
                name,
                Timestamp.from(now),
                Timestamp.from(now));
    }

    public static void seedMcpServer(
            JdbcTemplate jdbc,
            String id,
            String name,
            boolean enabled,
            VisibilityScope scope,
            String ownerDepartmentId,
            Instant now) {
        jdbc.update(
                "INSERT INTO mcp_servers (id, name, transport, config, enabled, visibility_scope,"
                        + " owner_department_id, created_at, updated_at) "
                        + "VALUES (?, ?, 'streamable_http', '{}'::jsonb, ?, ?, ?, ?, ?)",
                id,
                name,
                enabled,
                scope.value(),
                ownerDepartmentId,
                Timestamp.from(now),
                Timestamp.from(now));
    }

    public static void seedMcpTool(
            JdbcTemplate jdbc,
            String id,
            String serverId,
            String functionName,
            String description,
            boolean requiresApproval,
            Instant now) {
        jdbc.update(
                "INSERT INTO mcp_tools (id, server_id, remote_name, function_name, description,"
                        + " input_schema, output_schema, requires_approval,"
                        + " approval_summary_template, result_summary_template, created_at) "
                        + "VALUES (?, ?, ?, ?, ?, '{}'::jsonb, '{\"type\":\"object\"}'::jsonb, ?,"
                        + " '测试审批摘要', '测试结果摘要', ?)",
                id,
                serverId,
                functionName,
                functionName,
                description,
                requiresApproval,
                Timestamp.from(now));
    }

    public static void seedGrant(
            JdbcTemplate jdbc,
            String id,
            ResourceType resourceType,
            String resourceId,
            GrantTargetType targetType,
            String targetId,
            boolean includeSubdepartments,
            Instant now) {
        jdbc.update(
                "INSERT INTO resource_visibility_grants (id, resource_type, resource_id,"
                        + " target_type, target_id, include_subdepartments, created_at) "
                        + "VALUES (?, ?, ?, ?, ?, ?, ?)",
                id,
                resourceType.value(),
                resourceId,
                targetType.value(),
                targetId,
                includeSubdepartments,
                Timestamp.from(now));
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

    private static boolean isPostgresRequired() {
        return Boolean.parseBoolean(System.getProperty(REQUIRE_POSTGRES_PROPERTY))
                || "true".equalsIgnoreCase(System.getenv(REQUIRE_POSTGRES_ENV))
                || "true".equalsIgnoreCase(System.getenv("CI"));
    }
}
