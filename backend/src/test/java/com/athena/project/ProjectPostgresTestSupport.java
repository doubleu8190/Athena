package com.athena.project;

import static org.junit.jupiter.api.Assertions.fail;

import com.athena.config.TestProperties;
import com.athena.config.properties.EmbeddingProperties;
import com.athena.config.properties.QdrantProperties;
import com.athena.config.typehandler.StringListJsonbTypeHandler;
import com.athena.knowledge.client.RemoteEmbeddingClient;
import com.athena.knowledge.pipeline.ChineseTokenizer;
import com.athena.memory.client.MemoryQdrantClient;
import com.athena.memory.client.MemoryQdrantClient.MemoryPoint;
import com.athena.memory.client.MemoryQdrantClient.ScrollPage;
import com.athena.memory.client.MemoryQdrantClient.ScrolledMemoryPoint;
import com.athena.memory.service.MemoryIndexService;
import com.athena.memory.service.MemoryService;
import com.athena.security.enums.AuthProvider;
import com.athena.security.enums.UserStatus;
import com.athena.org.mapper.UserMapper;
import com.athena.preference.mapper.UserMemoryMapper;
import com.athena.preference.mapper.UserWorkProfileMapper;
import com.athena.project.event.ProjectDeletedEvent;
import com.athena.project.mapper.ProjectMapper;
import com.athena.project.service.ProjectService;
import com.athena.security.enums.UserRole;
import com.athena.security.model.AuthContext;
import com.athena.security.model.AuthUser;
import com.athena.session.mapper.SessionMapper;
import com.baomidou.mybatisplus.annotation.DbType;
import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.config.GlobalConfig;
import com.baomidou.mybatisplus.core.handlers.MybatisEnumTypeHandler;
import com.baomidou.mybatisplus.extension.plugins.MybatisPlusInterceptor;
import com.baomidou.mybatisplus.extension.plugins.inner.PaginationInnerInterceptor;
import com.baomidou.mybatisplus.extension.spring.MybatisSqlSessionFactoryBean;
import java.io.IOException;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Properties;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import javax.sql.DataSource;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import org.apache.ibatis.session.SqlSessionFactory;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Assumptions;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.beans.factory.config.YamlPropertiesFactoryBean;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.event.EventListener;
import org.springframework.core.env.PropertySource;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.EnableTransactionManagement;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

public final class ProjectPostgresTestSupport {

    private static final String REQUIRE_POSTGRES_PROPERTY = "athena.it.require-postgres";
    private static final String REQUIRE_POSTGRES_ENV = "ATHENA_IT_REQUIRE_POSTGRES";
    private static final String REQUIRE_QDRANT_PROPERTY = "athena.it.require-qdrant";
    private static final String REQUIRE_QDRANT_ENV = "ATHENA_IT_REQUIRE_QDRANT";

    private ProjectPostgresTestSupport() {
    }

    public record RecordedDeletionEvent(
            ProjectDeletedEvent event, boolean activeTransaction) {
    }

    public static final class ProjectDeletedEventRecorder {
        private final List<RecordedDeletionEvent> events = new CopyOnWriteArrayList<>();

        @EventListener
        public void onProjectDeleted(ProjectDeletedEvent event) {
            events.add(
                    new RecordedDeletionEvent(
                            event, TransactionSynchronizationManager.isActualTransactionActive()));
        }

        public List<RecordedDeletionEvent> events() {
            return List.copyOf(events);
        }

        public void clear() {
            events.clear();
        }
    }

    public record PgContext(
            DataSource dataSource,
            JdbcTemplate jdbc,
            TransactionTemplate transactionTemplate,
            ProjectMapper projectMapper,
            SessionMapper sessionMapper,
            ProjectService projectService,
            ProjectDeletedEventRecorder eventRecorder) {
    }

    public record PgQdrantContext(
            PgContext pg,
            MemoryService memoryService,
            MemoryIndexService memoryIndexService,
            MemoryQdrantClient qdrantClient,
            int vectorDimensions,
            String collectionName) {
    }

    @FunctionalInterface
    public interface PgTestAction {
        void run(PgContext ctx) throws Exception;
    }

    @FunctionalInterface
    public interface PgQdrantTestAction {
        void run(PgQdrantContext ctx) throws Exception;
    }

    @Configuration
    @EnableTransactionManagement(proxyTargetClass = true)
    static class ProjectTxConfig {

        @Bean
        PlatformTransactionManager transactionManager(DataSource dataSource) {
            return new DataSourceTransactionManager(dataSource);
        }

        @Bean
        ProjectDeletedEventRecorder projectDeletedEventRecorder() {
            return new ProjectDeletedEventRecorder();
        }

        @Bean
        ProjectService projectService(
                ProjectMapper projectMapper,
                SessionMapper sessionMapper,
                Clock clock,
                ApplicationEventPublisher eventPublisher) {
            return new ProjectService(
                    projectMapper,
                    new com.athena.session.service.SessionAccessService(sessionMapper),
                    clock,
                    eventPublisher,
                    null);
        }
    }

    @Configuration
    @EnableTransactionManagement(proxyTargetClass = true)
    static class ProjectMemoryTxConfig {

        @Bean
        PlatformTransactionManager transactionManager(DataSource dataSource) {
            return new DataSourceTransactionManager(dataSource);
        }

        @Bean
        ProjectDeletedEventRecorder projectDeletedEventRecorder() {
            return new ProjectDeletedEventRecorder();
        }

        @Bean
        ProjectService projectService(
                ProjectMapper projectMapper,
                SessionMapper sessionMapper,
                Clock clock,
                ApplicationEventPublisher eventPublisher) {
            return new ProjectService(
                    projectMapper,
                    new com.athena.session.service.SessionAccessService(sessionMapper),
                    clock,
                    eventPublisher,
                    null);
        }

        @Bean
        MemoryService memoryService(
                UserMemoryMapper memoryMapper,
                UserWorkProfileMapper profileMapper,
                UserMapper userMapper,
                ProjectMapper projectMapper,
                MemoryIndexService memoryIndexService,
                Clock clock) {
            com.athena.memory.service.MemoryRepository repo =
                    new com.athena.memory.service.MemoryRepository(
                            memoryMapper, profileMapper, new com.athena.org.service.UserLookupService(userMapper), projectMapper);
            com.athena.memory.service.MemoryGraphStoreSync sync =
                    new com.athena.memory.service.MemoryGraphStoreSync(null, repo);
            com.athena.memory.service.MemoryRetrievalService retrieval =
                    new com.athena.memory.service.MemoryRetrievalService(repo, sync, memoryIndexService);
            return new MemoryService(
                    repo,
                    sync,
                    retrieval,
                    new com.athena.memory.service.MemoryPromptRenderer(),
                    memoryIndexService,
                    clock);
        }
    }

    public static void withIsolatedSchema(String prefix, Instant clockInstant, PgTestAction action)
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

        DriverManagerDataSource adminDs = new DriverManagerDataSource(baseUrl, user, pass);
        JdbcTemplate adminJdbc = new JdbcTemplate(adminDs);
        String schema = prefix + "_" + UUID.randomUUID().toString().replace("-", "");
        adminJdbc.execute("CREATE SCHEMA " + schema);
        try {
            String sep = baseUrl.contains("?") ? "&" : "?";
            DriverManagerDataSource ds = new DriverManagerDataSource(
                    baseUrl + sep + "currentSchema=" + schema + ",public", user, pass);
            JdbcTemplate jdbc = new JdbcTemplate(ds);
            Flyway.configure()
                    .dataSource(ds)
                    .schemas(schema)
                    .defaultSchema(schema)
                    .locations("classpath:db/migration")
                    .load()
                    .migrate();

            SqlSessionTemplate sqlSession = createSqlSessionTemplate(ds, false);
            ProjectMapper projectMapper = sqlSession.getMapper(ProjectMapper.class);
            SessionMapper sessionMapper = sqlSession.getMapper(SessionMapper.class);
            Clock clock = Clock.fixed(clockInstant, ZoneOffset.UTC);

            try (AnnotationConfigApplicationContext appCtx =
                    new AnnotationConfigApplicationContext()) {
                appCtx.registerBean(DataSource.class, () -> ds);
                appCtx.registerBean(ProjectMapper.class, () -> projectMapper);
                appCtx.registerBean(SessionMapper.class, () -> sessionMapper);
                appCtx.registerBean(Clock.class, () -> clock);
                appCtx.register(ProjectTxConfig.class);
                appCtx.refresh();

                PlatformTransactionManager txManager =
                        appCtx.getBean(PlatformTransactionManager.class);
                ProjectService projectService = appCtx.getBean(ProjectService.class);
                ProjectDeletedEventRecorder eventRecorder =
                        appCtx.getBean(ProjectDeletedEventRecorder.class);
                PgContext ctx = new PgContext(
                        ds,
                        jdbc,
                        new TransactionTemplate(txManager),
                        projectMapper,
                        sessionMapper,
                        projectService,
                        eventRecorder);
                action.run(ctx);
            }
        } finally {
            adminJdbc.execute("DROP SCHEMA IF EXISTS " + schema + " CASCADE");
        }
    }

    public static void withIsolatedSchemaAndQdrant(
            String prefix, Instant clockInstant, PgQdrantTestAction action) throws Exception {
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

        QdrantProperties baseQdrant = loadYamlProperties("athena.qdrant", QdrantProperties.class, QdrantProperties.defaults());
        EmbeddingProperties embeddingProps = loadYamlProperties("athena.embedding", EmbeddingProperties.class, EmbeddingProperties.defaults());
        String qdrantBaseUrl = baseQdrant.url().replaceAll("/+$", "");
        String collection =
                "athena_memories_" + prefix + "_" + UUID.randomUUID().toString().replace("-", "");
        QdrantProperties qdrantProps = TestProperties.qdrant(baseQdrant)
                .memoryCollection(collection)
                .timeoutSeconds(5)
                .build();

        OkHttpClient http =
                new OkHttpClient.Builder()
                        .connectTimeout(Duration.ofSeconds(2))
                        .readTimeout(Duration.ofSeconds(5))
                        .writeTimeout(Duration.ofSeconds(5))
                        .build();
        try {
            if (!isQdrantHealthy(http, qdrantBaseUrl, qdrantProps.apiKey())) {
                return;
            }
            MemoryQdrantClient qdrantClient = new MemoryQdrantClient(qdrantProps, embeddingProps, http);
            qdrantClient.initialize();
            MemoryIndexService memoryIndexService =
                    new MemoryIndexService(
                            qdrantClient,
                            new RemoteEmbeddingClient(embeddingProps, http),
                            new ChineseTokenizer());

            DriverManagerDataSource adminDs = new DriverManagerDataSource(baseUrl, user, pass);
            JdbcTemplate adminJdbc = new JdbcTemplate(adminDs);
            String schema = prefix + "_" + UUID.randomUUID().toString().replace("-", "");
            adminJdbc.execute("CREATE SCHEMA " + schema);
            try {
                String sep = baseUrl.contains("?") ? "&" : "?";
                DriverManagerDataSource ds = new DriverManagerDataSource(
                        baseUrl + sep + "currentSchema=" + schema + ",public", user, pass);
                JdbcTemplate jdbc = new JdbcTemplate(ds);
                Flyway.configure()
                        .dataSource(ds)
                        .schemas(schema)
                        .defaultSchema(schema)
                        .locations("classpath:db/migration")
                        .load()
                        .migrate();

                SqlSessionTemplate sqlSession = createSqlSessionTemplate(ds, true);
                ProjectMapper projectMapper = sqlSession.getMapper(ProjectMapper.class);
                SessionMapper sessionMapper = sqlSession.getMapper(SessionMapper.class);
                UserMemoryMapper memoryMapper = sqlSession.getMapper(UserMemoryMapper.class);
                UserWorkProfileMapper profileMapper =
                        sqlSession.getMapper(UserWorkProfileMapper.class);
                UserMapper userMapper = sqlSession.getMapper(UserMapper.class);
                Clock clock = Clock.fixed(clockInstant, ZoneOffset.UTC);

                try (AnnotationConfigApplicationContext appCtx =
                        new AnnotationConfigApplicationContext()) {
                    appCtx.registerBean(DataSource.class, () -> ds);
                    appCtx.registerBean(ProjectMapper.class, () -> projectMapper);
                    appCtx.registerBean(SessionMapper.class, () -> sessionMapper);
                    appCtx.registerBean(UserMemoryMapper.class, () -> memoryMapper);
                    appCtx.registerBean(UserWorkProfileMapper.class, () -> profileMapper);
                    appCtx.registerBean(UserMapper.class, () -> userMapper);
                    appCtx.registerBean(MemoryIndexService.class, () -> memoryIndexService);
                    appCtx.registerBean(Clock.class, () -> clock);
                    appCtx.register(ProjectMemoryTxConfig.class);
                    appCtx.refresh();

                    PlatformTransactionManager txManager =
                            appCtx.getBean(PlatformTransactionManager.class);
                    ProjectService projectService = appCtx.getBean(ProjectService.class);
                    MemoryService memoryService = appCtx.getBean(MemoryService.class);
                    ProjectDeletedEventRecorder eventRecorder =
                            appCtx.getBean(ProjectDeletedEventRecorder.class);
                    PgContext pgCtx = new PgContext(
                            ds,
                            jdbc,
                            new TransactionTemplate(txManager),
                            projectMapper,
                            sessionMapper,
                            projectService,
                            eventRecorder);
                    PgQdrantContext ctx = new PgQdrantContext(
                            pgCtx,
                            memoryService,
                            memoryIndexService,
                            qdrantClient,
                            embeddingProps.dimensions(),
                            collection);
                    action.run(ctx);
                }
            } finally {
                memoryIndexService.shutdown();
                deleteQdrantCollectionQuietly(
                        http, qdrantBaseUrl, collection, qdrantProps.apiKey());
                adminJdbc.execute("DROP SCHEMA IF EXISTS " + schema + " CASCADE");
            }
        } finally {
            http.dispatcher().executorService().shutdown();
            http.connectionPool().evictAll();
        }
    }

    private static SqlSessionTemplate createSqlSessionTemplate(
            DataSource ds, boolean includeMemoryMappers) throws Exception {
        MybatisConfiguration configuration = new MybatisConfiguration();
        configuration.setMapUnderscoreToCamelCase(true);
        configuration.setDefaultEnumTypeHandler(MybatisEnumTypeHandler.class);
        configuration.getTypeHandlerRegistry().register(StringListJsonbTypeHandler.class);
        configuration.addMapper(ProjectMapper.class);
        configuration.addMapper(SessionMapper.class);
        if (includeMemoryMappers) {
            configuration.addMapper(UserMemoryMapper.class);
            configuration.addMapper(UserWorkProfileMapper.class);
            configuration.addMapper(UserMapper.class);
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

    public static void seedMemory(
            PgQdrantContext ctx,
            String memoryId,
            String userId,
            String scope,
            String projectId,
            String content,
            Instant now) {
        ctx.pg().jdbc().update(
                "INSERT INTO user_memories (id, user_id, scope, project_id, category, pinned,"
                        + " content, source, created_at, updated_at) "
                        + "VALUES (?, ?, ?, ?, 'fact', FALSE, ?, 'manual', ?, ?)",
                memoryId,
                userId,
                scope,
                projectId,
                content,
                Timestamp.from(now),
                Timestamp.from(now));
        float[] vector = new float[ctx.vectorDimensions()];
        Arrays.fill(vector, 0.1f);
        ctx.qdrantClient()
                .upsert(
                        new MemoryPoint(
                                memoryId,
                                userId,
                                scope,
                                projectId,
                                "fact",
                                false,
                                content,
                                vector));
    }

    public static Set<String> listQdrantMemoryIds(MemoryQdrantClient qdrantClient) {
        Set<String> ids = new LinkedHashSet<>();
        String offset = null;
        for (int page = 0; page < 20; page++) {
            ScrollPage scroll = qdrantClient.scrollPoints(offset, 100);
            for (ScrolledMemoryPoint point : scroll.points()) {
                if (point.memoryId() != null) {
                    ids.add(point.memoryId());
                }
            }
            offset = scroll.nextOffset();
            if (offset == null || offset.isBlank()) {
                break;
            }
        }
        return ids;
    }

    public static AuthContext seedMember(PgContext ctx, String userId, Instant now) {
        String email = userId.toLowerCase() + "@corp.com";
        ctx.jdbc().update(
                "INSERT INTO users (id, email, password_hash, display_name, status, role,"
                        + " auth_provider, created_at, updated_at) "
                        + "VALUES (?, ?, ?, ?, 'active', 'member', 'local', ?, ?)",
                userId,
                email,
                "bcrypt_hash_placeholder",
                "Member",
                Timestamp.from(now),
                Timestamp.from(now));
        return new AuthContext(
                new AuthUser(
                        userId,
                        email,
                        "Member",
                        UserStatus.ACTIVE,
                        UserRole.MEMBER,
                        AuthProvider.LOCAL,
                        null,
                        null,
                        now,
                        now),
                "ses_" + userId);
    }

    public static void seedSession(
            PgContext ctx, String sessionId, String ownerId, String projectId, Instant now) {
        ctx.jdbc().update(
                "INSERT INTO sessions (id, owner_id, title, project_id, created_at, updated_at) "
                        + "VALUES (?, ?, 'Bound Session', ?, ?, ?)",
                sessionId,
                ownerId,
                projectId,
                Timestamp.from(now),
                Timestamp.from(now));
    }

    public static void seedKnowledgeBaseBinding(
            PgContext ctx, String kbId, String projectId, String ownerId, Instant now) {
        ctx.jdbc().update(
                "INSERT INTO knowledge_bases (id, owner_id, name, visibility_scope,"
                        + " created_at, updated_at) "
                        + "VALUES (?, ?, 'Test KB', 'personal', ?, ?)",
                kbId,
                ownerId,
                Timestamp.from(now),
                Timestamp.from(now));
        ctx.jdbc().update(
                "INSERT INTO project_knowledge_bases (project_id, knowledge_base_id, owner_id,"
                        + " created_at) "
                        + "VALUES (?, ?, ?, ?)",
                projectId,
                kbId,
                ownerId,
                Timestamp.from(now));
    }

    public static void seedActiveRun(
            PgContext ctx, String runId, String sessionId, String ownerId, Instant now) {
        String threadId = "thr_" + runId;
        String branchId = "br_" + runId;
        Timestamp ts = Timestamp.from(now);
        ctx.transactionTemplate()
                .executeWithoutResult(
                        status -> {
                            ctx.jdbc().update(
                                    "INSERT INTO threads (id, session_id, owner_id,"
                                            + " default_graph_version_id, created_at, updated_at)"
                                            + " VALUES (?, ?, ?, 'gv_athena_conversation_v1', ?, ?)",
                                    threadId,
                                    sessionId,
                                    ownerId,
                                    ts,
                                    ts);
                            ctx.jdbc().update(
                                    "INSERT INTO thread_branches (id, thread_id, name, status,"
                                            + " created_at, updated_at)"
                                            + " VALUES (?, ?, 'main', 'ACTIVE', ?, ?)",
                                    branchId,
                                    threadId,
                                    ts,
                                    ts);
                            ctx.jdbc().update(
                                    "UPDATE threads SET active_branch_id = ? WHERE id = ?",
                                    branchId,
                                    threadId);
                            ctx.jdbc().update(
                                    "INSERT INTO graph_runs (id, thread_id, branch_id,"
                                            + " graph_version_id, session_id, owner_id, origin,"
                                            + " trigger_type, trigger_payload, status,"
                                            + " execution_epoch, max_attempts, usage,"
                                            + " queued_at, created_at, updated_at)"
                                            + " VALUES (?, ?, ?, 'gv_athena_conversation_v1', ?, ?,"
                                            + " 'user', 'USER_MESSAGE', '{}'::jsonb, 'RUNNING', 1, 3,"
                                            + " '{}'::jsonb, ?, ?, ?)",
                                    runId,
                                    threadId,
                                    branchId,
                                    sessionId,
                                    ownerId,
                                    ts,
                                    ts,
                                    ts);
                        });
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
        return isRequired(REQUIRE_POSTGRES_PROPERTY, REQUIRE_POSTGRES_ENV)
                || "true".equalsIgnoreCase(System.getenv("CI"));
    }

    private static boolean isQdrantHealthy(OkHttpClient http, String baseUrl, String apiKey) {
        Request.Builder req = new Request.Builder().url(baseUrl + "/healthz").get();
        if (apiKey != null && !apiKey.isBlank()) {
            req.header("api-key", apiKey);
        }
        try (Response resp = http.newCall(req.build()).execute()) {
            if (resp.isSuccessful()) {
                return true;
            }
            String message = "Qdrant health check returned HTTP " + resp.code();
            if (isRequired(REQUIRE_QDRANT_PROPERTY, REQUIRE_QDRANT_ENV)) {
                fail("Qdrant is required for integration tests (" + baseUrl + "): " + message);
            }
            Assumptions.assumeTrue(false, message);
            return false;
        } catch (IOException e) {
            if (isRequired(REQUIRE_QDRANT_PROPERTY, REQUIRE_QDRANT_ENV)) {
                fail(
                        "Qdrant is required for integration tests ("
                                + baseUrl
                                + "): "
                                + e.getMessage(),
                        e);
            }
            Assumptions.assumeTrue(false, "Qdrant unavailable: " + e.getMessage());
            return false;
        }
    }

    private static void deleteQdrantCollectionQuietly(
            OkHttpClient http, String baseUrl, String collection, String apiKey) {
        Request.Builder req =
                new Request.Builder().url(baseUrl + "/collections/" + collection).delete();
        if (apiKey != null && !apiKey.isBlank()) {
            req.header("api-key", apiKey);
        }
        try (Response ignored = http.newCall(req.build()).execute()) {
            // best-effort test collection cleanup
        } catch (IOException ignored) {
            // best-effort test collection cleanup
        }
    }

    private static <T> T loadYamlProperties(String prefix, Class<T> type, T fallback) throws IOException {
        StandardEnvironment env = new StandardEnvironment();
        List<PropertySource<?>> yamlSources =
                new YamlPropertySourceLoader()
                        .load("application.yml", new ClassPathResource("application.yml"));
        for (PropertySource<?> source : yamlSources) {
            env.getPropertySources().addLast(source);
        }
        return Binder.get(env).bind(prefix, type).orElse(fallback);
    }

    private static boolean isRequired(String sysProp, String envVar) {
        return Boolean.parseBoolean(System.getProperty(sysProp))
                || "true".equalsIgnoreCase(System.getenv(envVar));
    }
}
