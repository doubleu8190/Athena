package com.athena.skill;

import static org.junit.jupiter.api.Assertions.fail;

import com.athena.access.mapper.ResourceVisibilityGrantMapper;
import com.athena.access.service.AccessPolicyService;
import com.athena.common.JsonSchemaArgumentsValidator;
import com.athena.config.TestProperties;
import com.athena.config.JacksonConfig;
import com.athena.config.properties.SandboxProperties;
import com.athena.config.properties.SkillProperties;
import com.athena.config.properties.StorageProperties;
import com.athena.file.mapper.SessionFileMapper;
import com.athena.file.service.SessionFileService;
import com.athena.org.enums.DepartmentStatus;
import com.athena.org.mapper.DepartmentMapper;
import com.athena.org.mapper.DeptAdminScopeMapper;
import com.athena.org.mapper.UserDepartmentMapper;
import com.athena.org.mapper.UserMapper;
import com.athena.sandbox.LocalProcessSandboxClient;
import com.athena.sandbox.SandboxExecutionClient;
import com.athena.sandbox.SandboxToolExecutor;
import com.athena.security.enums.AuthProvider;
import com.athena.security.enums.UserRole;
import com.athena.security.enums.UserStatus;
import com.athena.security.model.AuthContext;
import com.athena.security.model.AuthUser;
import com.athena.session.mapper.SessionMapper;
import com.athena.skill.controller.SkillController;
import com.athena.skill.mapper.SkillExecutionMapper;
import com.athena.skill.mapper.SkillMapper;
import com.athena.skill.mapper.SkillVersionMapper;
import com.athena.skill.runtime.MarkdownSkillParser;
import com.athena.skill.runtime.SkillPackageService;
import com.athena.skill.runtime.SkillScriptExecutor;
import com.athena.skill.service.PersonalSkillService;
import com.athena.skill.service.SkillService;
import com.athena.storage.ObjectStorageService;
import com.athena.tool.runtime.ToolArgumentsValidator;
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
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Properties;
import java.util.UUID;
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
 * Skill 模块真实 PostgreSQL 隔离 Schema + 真实 MinIO + 真实本地沙箱集成测试支撑类（0 Mock / 0 Proxy）。
 */
public final class SkillIntegrationTestSupport {

    public static final Instant DEFAULT_NOW = Instant.parse("2026-12-06T11:00:00Z");

    private static final String REQUIRE_POSTGRES_PROPERTY = "athena.it.require-postgres";
    private static final String REQUIRE_POSTGRES_ENV = "ATHENA_IT_REQUIRE_POSTGRES";
    private static final String REQUIRE_MINIO_PROPERTY = "athena.it.require-minio";
    private static final String REQUIRE_MINIO_ENV = "ATHENA_IT_REQUIRE_MINIO";

    private SkillIntegrationTestSupport() {
    }

    public record SkillTestContext(
            JdbcTemplate jdbc,
            Clock clock,
            SkillProperties skillProperties,
            SandboxProperties sandboxProperties,
            ObjectStorageService objectStorageService,
            AccessPolicyService accessPolicyService,
            SkillMapper skillMapper,
            SkillVersionMapper versionMapper,
            SkillExecutionMapper executionMapper,
            MarkdownSkillParser markdownParser,
            SkillPackageService packageService,
            SkillService skillService,
            PersonalSkillService personalSkillService,
            SandboxToolExecutor sandboxToolExecutor,
            SkillScriptExecutor scriptExecutor,
            MockMvc mockMvc) {
    }

    @FunctionalInterface
    public interface SkillContextAction {
        void run(SkillTestContext ctx) throws Exception;
    }

    @FunctionalInterface
    public interface MinioAction {
        void run(ObjectStorageService storage, SkillPackageService packageService) throws Exception;
    }

    @Configuration
    @EnableTransactionManagement(proxyTargetClass = true)
    static class SkillTestSpringConfig {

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
                    new com.athena.org.service.UserLookupService(userMapper),
                    departmentMapper,
                    userDepartmentMapper,
                    deptAdminScopeMapper,
                    grantMapper,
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
                    new com.athena.session.service.SessionAccessService(sessionMapper),
                    objectStorageService,
                    transactionTemplate,
                    new com.athena.file.service.SessionFileTextReader(objectStorageService),
                    clock);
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
                    new com.athena.file.service.DefaultSandboxFilePort(sessionFileMapper, sessionFileService),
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
                    markdownParser,
                    accessPolicyService,
                    new com.athena.skill.service.SkillPackageImportService(
                            skillMapper,
                            versionMapper,
                            markdownParser,
                            packageService,
                            accessPolicyService,
                            transactionTemplate),
                    new com.athena.skill.service.SkillExecutionLogService(executionMapper, objectStorageService));
        }

        @Bean
        PersonalSkillService personalSkillService(
                SkillService skillService,
                SkillMapper skillMapper,
                SkillVersionMapper versionMapper,
                MarkdownSkillParser markdownParser) {
            return new PersonalSkillService(
                    skillService, skillMapper, versionMapper, markdownParser);
        }

        @Bean
        JsonSchemaArgumentsValidator argumentsValidator() {
            return new ToolArgumentsValidator();
        }

        @Bean
        SandboxExecutionClient sandboxExecutionClient(
                SandboxProperties sandboxProperties, SkillProperties skillProperties) {
            return new LocalProcessSandboxClient(sandboxProperties, skillProperties);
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
    }

    public static void withMinio(Consumer<TestProperties.SkillBuilder> skillCustomizer, MinioAction action)
            throws Exception {
        StorageProperties storageProps = probeMinioOrSkip();
        if (storageProps == null) {
            return;
        }
        TestProperties.SkillBuilder skillBuilder = TestProperties.skill();
        if (skillCustomizer != null) {
            skillCustomizer.accept(skillBuilder);
        }
        SkillProperties skillProps = skillBuilder.build();
        ObjectStorageService storage = new ObjectStorageService(storageProps);
        SkillPackageService packageService = new SkillPackageService(storage, skillProps);
        action.run(storage, packageService);
    }

    public static void withIsolatedPgAndMinio(
            String prefix, Consumer<TestProperties.SkillBuilder> skillCustomizer, SkillContextAction action)
            throws Exception {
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
        StorageProperties storageProps = probeMinioOrSkip();
        if (storageProps == null) {
            return;
        }

        DriverManagerDataSource adminDs = new DriverManagerDataSource(baseUrl, user, pass);
        JdbcTemplate adminJdbc = new JdbcTemplate(adminDs);
        String schema = prefix + "_" + UUID.randomUUID().toString().replace("-", "");
        adminJdbc.execute("CREATE SCHEMA " + schema);
        ObjectStorageService objectStorageService = new ObjectStorageService(storageProps);
        JdbcTemplate jdbc = null;
        try {
            String sep = baseUrl.contains("?") ? "&" : "?";
            DriverManagerDataSource ds =
                    new DriverManagerDataSource(
                            baseUrl + sep + "currentSchema=" + schema + ",public", user, pass);
            jdbc = new JdbcTemplate(ds);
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
            configuration.addMapper(SessionMapper.class);
            configuration.addMapper(SessionFileMapper.class);
            configuration.addMapper(SkillMapper.class);
            configuration.addMapper(SkillVersionMapper.class);
            configuration.addMapper(SkillExecutionMapper.class);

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

            TestProperties.SkillBuilder skillBuilder = TestProperties.skill();
            if (skillCustomizer != null) {
                skillCustomizer.accept(skillBuilder);
            }
            SkillProperties skillProps = skillBuilder.build();
            SandboxProperties sandboxProps = SandboxProperties.defaults();
            Clock clock = Clock.fixed(DEFAULT_NOW, ZoneOffset.UTC);

            try (AnnotationConfigApplicationContext appCtx =
                    new AnnotationConfigApplicationContext()) {
                appCtx.registerBean(DataSource.class, () -> ds);
                appCtx.registerBean(Clock.class, () -> clock);
                appCtx.registerBean(SkillProperties.class, () -> skillProps);
                appCtx.registerBean(SandboxProperties.class, () -> sandboxProps);
                appCtx.registerBean(ObjectStorageService.class, () -> objectStorageService);
                appCtx.registerBean(UserMapper.class, () -> sqlSession.getMapper(UserMapper.class));
                appCtx.registerBean(
                        DepartmentMapper.class, () -> sqlSession.getMapper(DepartmentMapper.class));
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
                        SessionMapper.class, () -> sqlSession.getMapper(SessionMapper.class));
                appCtx.registerBean(
                        SessionFileMapper.class,
                        () -> sqlSession.getMapper(SessionFileMapper.class));
                appCtx.registerBean(
                        SkillMapper.class, () -> sqlSession.getMapper(SkillMapper.class));
                appCtx.registerBean(
                        SkillVersionMapper.class,
                        () -> sqlSession.getMapper(SkillVersionMapper.class));
                appCtx.registerBean(
                        SkillExecutionMapper.class,
                        () -> sqlSession.getMapper(SkillExecutionMapper.class));
                appCtx.register(SkillTestSpringConfig.class);
                appCtx.refresh();

                SkillService skillService = appCtx.getBean(SkillService.class);
                PersonalSkillService personalSkillService =
                        appCtx.getBean(PersonalSkillService.class);
                MockMvc mockMvc = standaloneMockMvc(skillService, personalSkillService);

                SkillTestContext ctx =
                        new SkillTestContext(
                                jdbc,
                                clock,
                                skillProps,
                                sandboxProps,
                                objectStorageService,
                                appCtx.getBean(AccessPolicyService.class),
                                appCtx.getBean(SkillMapper.class),
                                appCtx.getBean(SkillVersionMapper.class),
                                appCtx.getBean(SkillExecutionMapper.class),
                                appCtx.getBean(MarkdownSkillParser.class),
                                appCtx.getBean(SkillPackageService.class),
                                skillService,
                                personalSkillService,
                                appCtx.getBean(SandboxToolExecutor.class),
                                appCtx.getBean(SkillScriptExecutor.class),
                                mockMvc);
                action.run(ctx);
            }
        } finally {
            cleanupUploadedObjects(jdbc, objectStorageService);
            adminJdbc.execute("DROP SCHEMA IF EXISTS " + schema + " CASCADE");
        }
    }

    public static MockMvc standaloneMockMvc(
            SkillService skillService, PersonalSkillService personalSkillService) {
        ObjectMapper webMapper =
                JacksonConfig.sharedJsonMapper()
                        .copy()
                        .setPropertyNamingStrategy(PropertyNamingStrategies.SNAKE_CASE)
                        .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
        return MockMvcBuilders.standaloneSetup(
                        new SkillController(skillService, personalSkillService))
                .setControllerAdvice(new GlobalExceptionHandler())
                .setMessageConverters(new MappingJackson2HttpMessageConverter(webMapper))
                .build();
    }

    public static AuthContext authContext(String userId, UserRole role, Instant now) {
        return new AuthContext(
                new AuthUser(
                        userId,
                        userId + "@athena.local",
                        userId,
                        UserStatus.ACTIVE,
                        role,
                        AuthProvider.LOCAL,
                        null,
                        null,
                        now,
                        now),
                "sess_" + userId);
    }

    public static AuthContext seedUser(
            JdbcTemplate jdbc, String userId, UserRole role, Instant now) {
        jdbc.update(
                "INSERT INTO users (id, email, password_hash, display_name, status, role,"
                        + " auth_provider, created_at, updated_at)"
                        + " VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)",
                userId,
                userId + "@athena.local",
                "argon2id_test_placeholder",
                userId,
                UserStatus.ACTIVE.value(),
                role.value(),
                AuthProvider.LOCAL.value(),
                Timestamp.from(now),
                Timestamp.from(now));
        return authContext(userId, role, now);
    }

    public static void seedDepartment(
            JdbcTemplate jdbc, String deptId, String name, String parentId, Instant now) {
        String path = parentId == null ? "/" + deptId + "/" : "/" + parentId + "/" + deptId + "/";
        jdbc.update(
                "INSERT INTO departments (id, external_id, name, parent_id, path, status,"
                        + " sort_order, created_at, updated_at)"
                        + " VALUES (?, ?, ?, ?, ?, ?, 0, ?, ?)",
                deptId,
                "ext_" + deptId,
                name,
                parentId,
                path,
                DepartmentStatus.ACTIVE.value(),
                Timestamp.from(now),
                Timestamp.from(now));
    }

    public static void seedUserDepartment(
            JdbcTemplate jdbc, String userId, String deptId, boolean primary, Instant now) {
        jdbc.update(
                "INSERT INTO user_departments (user_id, department_id, primary_department)"
                        + " VALUES (?, ?, ?)",
                userId,
                deptId,
                primary);
    }

    public static void seedDeptAdminScope(
            JdbcTemplate jdbc,
            String userId,
            String deptId,
            boolean includeSubdepts,
            Instant now) {
        jdbc.update(
                "INSERT INTO dept_admin_scopes (user_id, department_id,"
                        + " include_subdepartments, created_at) VALUES (?, ?, ?, ?)",
                userId,
                deptId,
                includeSubdepts,
                Timestamp.from(now));
    }

    public static void seedSessionAndRunToolCall(
            JdbcTemplate jdbc,
            String userId,
            String sessionId,
            String runId,
            String toolCallId,
            Instant now) {
        Timestamp ts = Timestamp.from(now);
        String modelProfileId = "mp_skill_test";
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
                                    + " VALUES (?, ?, 'Skill Test Session', ?, ?)"
                                    + " ON CONFLICT (id) DO NOTHING",
                            sessionId,
                            userId,
                            ts,
                            ts);
                    jdbc.update(
                            "INSERT INTO llm_providers (id, name, driver_key, base_url,"
                                    + " api_key_ciphertext, api_key_nonce, api_key_encryption_key_version,"
                                    + " enabled, created_at, updated_at)"
                                    + " VALUES ('llmprov_' || ?, 'Skill Test Provider', 'standard_openai',"
                                    + " 'http://localhost', ?::bytea, ?::bytea, 1, true, ?, ?)"
                                    + " ON CONFLICT (id) DO NOTHING",
                            modelProfileId,
                            new byte[] {1},
                            new byte[] {2},
                            ts,
                            ts);
                    jdbc.update(
                            "INSERT INTO llm_model_profile_versions (id, provider_id, name, protocol,"
                                    + " base_url, model, context_window_tokens,"
                                    + " tokenizer_encoding, max_output_tokens,"
                                    + " request_timeout_seconds, execution_timeout_seconds,"
                                    + " max_concurrency, created_at, updated_at)"
                                    + " VALUES (?, 'llmprov_' || ?, 'Skill Test Model', 'chat_completions',"
                                    + " 'http://localhost', 'test-model',"
                                    + " 8192, 'cl100k_base', 2048, 30, 60, 4, ?, ?)"
                                    + " ON CONFLICT (id) DO NOTHING",
                            modelProfileId,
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
                                    + " VALUES (?, ?, ?, ?, ?, 'builtin_skill_execute', 'builtin',"
                                    + " 'skill_execute', 1, 'executing', ?)"
                                    + " ON CONFLICT (id) DO NOTHING",
                            toolCallId,
                            runId,
                            sessionId,
                            "proto_" + toolCallId,
                            nextOrdinal == null ? 1 : nextOrdinal,
                            callMsgId);
                });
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

    public static void deleteQuietly(ObjectStorageService storage, String key) {
        if (key == null || key.isBlank()) {
            return;
        }
        try {
            storage.delete(key);
        } catch (Exception ignored) {
        }
    }

    private static void cleanupUploadedObjects(
            JdbcTemplate jdbc, ObjectStorageService objectStorageService) {
        if (jdbc == null) {
            return;
        }
        try {
            List<String> pkgKeys =
                    jdbc.queryForList(
                            "SELECT object_key FROM skill_versions WHERE object_key IS NOT NULL",
                            String.class);
            pkgKeys.forEach(k -> deleteQuietly(objectStorageService, k));
        } catch (Exception ignored) {
        }
        try {
            List<String> logKeys =
                    jdbc.queryForList(
                            "SELECT log_object_key FROM skill_executions"
                                    + " WHERE log_object_key IS NOT NULL",
                            String.class);
            logKeys.forEach(k -> deleteQuietly(objectStorageService, k));
        } catch (Exception ignored) {
        }
        try {
            List<String> fileKeys =
                    jdbc.queryForList(
                            "SELECT object_key FROM session_files WHERE object_key IS NOT NULL",
                            String.class);
            fileKeys.forEach(k -> deleteQuietly(objectStorageService, k));
        } catch (Exception ignored) {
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
        StorageProperties storageProps = loadStorageProperties();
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

    private static StorageProperties loadStorageProperties() throws IOException {
        StandardEnvironment env = new StandardEnvironment();
        List<PropertySource<?>> yamlSources =
                new YamlPropertySourceLoader()
                        .load("application.yml", new ClassPathResource("application.yml"));
        for (PropertySource<?> source : yamlSources) {
            env.getPropertySources().addLast(source);
        }
        return Binder.get(env).bind("athena.storage", StorageProperties.class).get();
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
