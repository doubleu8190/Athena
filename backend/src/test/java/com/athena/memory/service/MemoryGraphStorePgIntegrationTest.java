package com.athena.memory.service;

import com.athena.common.ThrowingBiConsumer;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.athena.common.SearchTextTokenizer;
import com.athena.common.TextEmbeddingPort;
import com.athena.config.typehandler.JsonbMapTypeHandler;
import com.athena.config.typehandler.StringArrayTypeHandler;
import com.athena.config.properties.EmbeddingProperties;
import com.athena.config.properties.QdrantProperties;
import com.athena.memory.store.GraphStoreItemMapper;
import com.athena.memory.store.PostgresGraphStore;
import com.athena.common.store.StoreAccessContext;
import com.athena.common.store.StoreItem;
import com.athena.memory.client.MemoryQdrantClient;
import com.athena.memory.model.MemoryModels.SaveMemoryOutcome;
import com.athena.org.mapper.UserMapper;
import com.athena.preference.entity.UserMemoryEntity;
import com.athena.preference.enums.UserMemorySource;
import com.athena.preference.mapper.UserMemoryMapper;
import com.athena.preference.mapper.UserWorkProfileMapper;
import com.athena.project.mapper.ProjectMapper;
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
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Properties;
import java.util.Set;
import java.util.UUID;
import okhttp3.OkHttpClient;
import org.apache.ibatis.session.SqlSessionFactory;
import org.apache.ibatis.type.TypeHandlerRegistry;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.beans.factory.config.YamlPropertiesFactoryBean;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

class MemoryGraphStorePgIntegrationTest {

    @Test
    void mirrorsCrudProjectCleanupAndEnforcesAclAndEvalIsolation() throws Exception {
        withIsolatedSchema(
                "mem_graph_store",
                (jdbc, sqlSession) -> {
                    Timestamp now = Timestamp.from(Instant.now());
                    jdbc.update(
                            "INSERT INTO users (id, status, auth_provider, created_at, updated_at)"
                                    + " VALUES ('u_owner', 'active', 'mock', ?, ?)",
                            now,
                            now);
                    jdbc.update(
                            "INSERT INTO projects (id, owner_id, name, instructions, created_at, updated_at)"
                                    + " VALUES ('p_1', 'u_owner', 'Alpha', '', ?, ?)",
                            now,
                            now);

                    UserMemoryMapper memoryMapper = sqlSession.getMapper(UserMemoryMapper.class);
                    UserWorkProfileMapper profileMapper = sqlSession.getMapper(UserWorkProfileMapper.class);
                    UserMapper userMapper = sqlSession.getMapper(UserMapper.class);
                    ProjectMapper projectMapper = sqlSession.getMapper(ProjectMapper.class);
                    GraphStoreItemMapper storeMapper = sqlSession.getMapper(GraphStoreItemMapper.class);
                    PostgresGraphStore graphStore = new PostgresGraphStore(storeMapper, null);
                    MemoryIndexService indexService = new NoopMemoryIndexService();

                    MemoryRepository repo = new MemoryRepository(
                            memoryMapper, profileMapper, new com.athena.org.service.UserLookupService(userMapper), projectMapper);
                    MemoryGraphStoreSync sync = new MemoryGraphStoreSync(graphStore, repo);
                    MemoryRetrievalService retrieval = new MemoryRetrievalService(repo, sync, indexService);
                    MemoryService service = new MemoryService(
                            repo,
                            sync,
                            retrieval,
                            new MemoryPromptRenderer(),
                            indexService,
                            Clock.systemUTC());

                    SaveMemoryOutcome personal = service.saveMemory(
                            "u_owner", "偏好简明中文", "personal", null, "preference", true,
                            UserMemorySource.MANUAL, null, null);
                    SaveMemoryOutcome project = service.saveMemory(
                            "u_owner", "Alpha 使用 Java 25", "project", "p_1", "fact", false,
                            UserMemorySource.MANUAL, null, null);
                    SaveMemoryOutcome evalOnly = service.saveMemory(
                            "u_owner", "评测隔离记忆", "personal", null, "fact", false,
                            UserMemorySource.MANUAL, null, "trial_1");

                    List<String> personalNs = List.of("org", "default", "users", "u_owner", "memories");
                    List<String> projectNs = List.of("org", "default", "users", "u_owner", "projects", "p_1", "memories");
                    StoreAccessContext ownerAccess = StoreAccessContext.user("u_owner", "default", Set.of(), Set.of());
                    StoreAccessContext otherAccess = StoreAccessContext.user("u_other", "default", Set.of(), Set.of());
                    StoreAccessContext adminAccess = StoreAccessContext.superAdmin("u_admin", "default");

                    assertTrue(graphStore.get(personalNs, personal.memory().id(), ownerAccess).isPresent());
                    assertTrue(graphStore.get(personalNs, personal.memory().id(), adminAccess).isPresent());
                    assertFalse(graphStore.get(personalNs, personal.memory().id(), otherAccess).isPresent());
                    assertTrue(graphStore.get(projectNs, project.memory().id(), ownerAccess).isPresent());
                    assertFalse(graphStore.get(personalNs, evalOnly.memory().id(), adminAccess).isPresent());

                    service.updateMemory("u_owner", personal.memory().id(), "偏好平实客观中文", null, null);
                    StoreItem updated = graphStore.get(personalNs, personal.memory().id(), ownerAccess).orElseThrow();
                    assertEquals("偏好平实客观中文", updated.value().get("content"));

                    service.deleteProjectMemories("u_owner", "p_1");
                    assertFalse(graphStore.get(projectNs, project.memory().id(), ownerAccess).isPresent());
                    assertTrue(graphStore.get(personalNs, personal.memory().id(), ownerAccess).isPresent());

                    service.deleteMemory("u_owner", personal.memory().id());
                    assertFalse(graphStore.get(personalNs, personal.memory().id(), ownerAccess).isPresent());
                });
    }

    private static final class NoopMemoryIndexService extends MemoryIndexService {
        NoopMemoryIndexService() {
            super(
                    new MemoryQdrantClient(
                            QdrantProperties.defaults(),
                            EmbeddingProperties.defaults(),
                            new OkHttpClient()),
                    new TextEmbeddingPort() {
                        @Override
                        public boolean isConfigured() {
                            return false;
                        }

                        @Override
                        public List<float[]> embed(List<String> texts) {
                            return List.of();
                        }
                    },
                    new SearchTextTokenizer() {
                        @Override
                        public List<String> tokenize(String text) {
                            return List.of();
                        }

                        @Override
                        public String buildSearchDocumentText(String text) {
                            return "";
                        }

                        @Override
                        public String buildQueryText(List<String> tokens) {
                            return "";
                        }
                    },
                    1,
                    1,
                    1,
                    1,
                    1);
        }

        @Override
        public void indexMemoryAsync(UserMemoryEntity entity) {
        }

        @Override
        public void deleteMemoryAsync(String memoryId) {
        }

        @Override
        public void deleteProjectMemoriesAsync(String userId, String projectId) {
        }
    }

    private static void withIsolatedSchema(
            String prefix, ThrowingBiConsumer<JdbcTemplate, SqlSessionTemplate> action) throws Exception {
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
            SqlSessionTemplate sqlSession = createSqlSession(ds);
            action.accept(new JdbcTemplate(ds), sqlSession);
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

        configuration.addMapper(UserMemoryMapper.class);
        configuration.addMapper(UserWorkProfileMapper.class);
        configuration.addMapper(UserMapper.class);
        configuration.addMapper(ProjectMapper.class);
        configuration.addMapper(GraphStoreItemMapper.class);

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
            Assumptions.assumeTrue(false, "PostgreSQL unavailable: " + e.getMessage());
            return false;
        }
    }
}
