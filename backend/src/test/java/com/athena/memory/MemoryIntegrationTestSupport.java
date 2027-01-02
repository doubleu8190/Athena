package com.athena.memory;

import com.athena.common.ThrowingConsumer;
import static org.junit.jupiter.api.Assertions.fail;

import com.athena.common.TextEmbeddingPort;
import com.athena.config.TestProperties;
import com.athena.config.properties.EmbeddingProperties;
import com.athena.config.properties.QdrantProperties;
import com.athena.config.JacksonConfig;
import com.athena.knowledge.pipeline.ChineseTokenizer;
import com.athena.memory.client.MemoryQdrantClient;
import com.athena.memory.store.GraphStoreItemMapper;
import com.athena.memory.service.MemoryIndexService;
import com.athena.org.mapper.UserMapper;
import com.athena.preference.mapper.UserMemoryMapper;
import com.athena.preference.mapper.UserWorkProfileMapper;
import com.athena.project.mapper.ProjectMapper;
import com.athena.security.enums.AuthProvider;
import com.athena.security.enums.UserRole;
import com.athena.security.enums.UserStatus;
import com.baomidou.mybatisplus.annotation.DbType;
import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.config.GlobalConfig;
import com.baomidou.mybatisplus.core.handlers.MybatisEnumTypeHandler;
import com.baomidou.mybatisplus.extension.plugins.MybatisPlusInterceptor;
import com.baomidou.mybatisplus.extension.plugins.inner.PaginationInnerInterceptor;
import com.baomidou.mybatisplus.extension.spring.MybatisSqlSessionFactoryBean;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Properties;
import java.util.UUID;
import javax.sql.DataSource;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import org.apache.ibatis.session.SqlSessionFactory;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Assumptions;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.beans.factory.config.YamlPropertiesFactoryBean;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.env.PropertySource;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Memory 模块真实 PostgreSQL + 真实 Qdrant 集成测试辅助类（零 Mock / 零 Proxy）。
 */
public final class MemoryIntegrationTestSupport {

    private static final String REQUIRE_POSTGRES_PROPERTY = "athena.it.require-postgres";
    private static final String REQUIRE_POSTGRES_ENV = "ATHENA_IT_REQUIRE_POSTGRES";
    private static final String REQUIRE_QDRANT_PROPERTY = "athena.it.require-qdrant";
    private static final String REQUIRE_QDRANT_ENV = "ATHENA_IT_REQUIRE_QDRANT";
    private static final ObjectMapper JSON = JacksonConfig.sharedJsonMapper();
    private static final MediaType APPLICATION_JSON = MediaType.get("application/json");

    private MemoryIntegrationTestSupport() {}

    public record PgContext(
            DataSource dataSource,
            JdbcTemplate jdbc,
            TransactionTemplate transactionTemplate,
            UserMemoryMapper memoryMapper,
            UserWorkProfileMapper profileMapper,
            UserMapper userMapper,
            ProjectMapper projectMapper,
            GraphStoreItemMapper graphStoreItemMapper) {}

    public record QdrantContext(
            QdrantProperties qdrantProperties,
            OkHttpClient http,
            MemoryQdrantClient qdrantClient,
            String baseUrl,
            String collectionName) {

        public void upsertRawPoint(String pointId, float[] vector, Map<String, Object> payload)
                throws IOException {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("id", pointId);
            row.put("vector", Map.of("dense", vector));
            row.put("payload", payload);
            Request.Builder req =
                    new Request.Builder()
                            .url(baseUrl + "/collections/" + collectionName + "/points?wait=true")
                            .put(
                                    RequestBody.create(
                                            JSON.writeValueAsBytes(Map.of("points", List.of(row))),
                                            APPLICATION_JSON));
            String apiKey = qdrantProperties.apiKey();
            if (apiKey != null && !apiKey.isBlank()) {
                req.header("api-key", apiKey);
            }
            try (Response resp = http.newCall(req.build()).execute()) {
                if (!resp.isSuccessful()) {
                    throw new IOException("Qdrant raw upsert failed with HTTP " + resp.code());
                }
            }
        }
    }

    public static final class DeterministicEmbeddingPort implements TextEmbeddingPort {

        private final int dimensions;
        private final Runnable beforeEmbed;

        public DeterministicEmbeddingPort(int dimensions) {
            this(dimensions, null);
        }

        public DeterministicEmbeddingPort(int dimensions, Runnable beforeEmbed) {
            this.dimensions = dimensions;
            this.beforeEmbed = beforeEmbed;
        }

        @Override
        public boolean isConfigured() {
            return true;
        }

        @Override
        public List<float[]> embed(List<String> texts) {
            if (beforeEmbed != null) {
                beforeEmbed.run();
            }
            List<float[]> result = new ArrayList<>(texts.size());
            for (String text : texts) {
                result.add(deterministicVector(text, dimensions));
            }
            return result;
        }
    }

public static void withIsolatedPostgres(String prefix, ThrowingConsumer<PgContext> action) throws Exception {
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
            SqlSessionTemplate sqlSession = new SqlSessionTemplate(factory);
            TransactionTemplate tx = new TransactionTemplate(new DataSourceTransactionManager(ds));

            PgContext ctx =
                    new PgContext(
                            ds,
                            jdbc,
                            tx,
                            sqlSession.getMapper(UserMemoryMapper.class),
                            sqlSession.getMapper(UserWorkProfileMapper.class),
                            sqlSession.getMapper(UserMapper.class),
                            sqlSession.getMapper(ProjectMapper.class),
                            sqlSession.getMapper(GraphStoreItemMapper.class));
            action.accept(ctx);
        } finally {
            adminJdbc.execute("DROP SCHEMA IF EXISTS " + schema + " CASCADE");
        }
    }

    public static void withIsolatedQdrant(
            String prefix, int dimensions, ThrowingConsumer<QdrantContext> action) throws Exception {
        QdrantProperties baseQdrant = loadYamlProperties("athena.qdrant", QdrantProperties.class, QdrantProperties.defaults());
        EmbeddingProperties embeddingProps = TestProperties.embedding(
                loadYamlProperties("athena.embedding", EmbeddingProperties.class, EmbeddingProperties.defaults()))
                .dimensions(dimensions)
                .build();
        String baseUrl = baseQdrant.url().replaceAll("/+$", "");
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
            if (!isQdrantHealthy(http, baseUrl, qdrantProps.apiKey())) {
                return;
            }
            MemoryQdrantClient qdrantClient = new MemoryQdrantClient(qdrantProps, embeddingProps, http);
            qdrantClient.initialize();
            try {
                action.accept(new QdrantContext(qdrantProps, http, qdrantClient, baseUrl, collection));
            } finally {
                deleteQdrantCollectionQuietly(
                        http, baseUrl, collection, qdrantProps.apiKey());
            }
        } finally {
            http.dispatcher().executorService().shutdown();
            http.connectionPool().evictAll();
        }
    }

    public static MemoryIndexService createIndexService(
            QdrantContext qdrant, int dimensions, Runnable beforeEmbed) {
        return new MemoryIndexService(
                qdrant.qdrantClient(),
                new DeterministicEmbeddingPort(dimensions, beforeEmbed),
                new ChineseTokenizer());
    }

    public static float[] deterministicVector(String text, int dimensions) {
        float[] vec = new float[dimensions];
        String normalized = text == null ? "" : text;
        for (int i = 0; i < normalized.length(); i++) {
            int bucket = Math.floorMod(normalized.charAt(i) + i * 31, dimensions);
            vec[bucket] += 1.0f;
        }
        double norm = 0.0;
        for (float v : vec) {
            norm += v * v;
        }
        if (norm == 0.0) {
            vec[0] = 1.0f;
            return vec;
        }
        float inv = (float) (1.0 / Math.sqrt(norm));
        for (int i = 0; i < dimensions; i++) {
            vec[i] *= inv;
        }
        return vec;
    }

    public static void seedUser(PgContext pg, String userId, Instant now) {
        Timestamp ts = Timestamp.from(now);
        pg.jdbc()
                .update(
                        "INSERT INTO users (id, email, password_hash, display_name, status, role,"
                                + " auth_provider, created_at, updated_at)"
                                + " VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?) ON CONFLICT (id) DO NOTHING",
                        userId,
                        userId + "@example.com",
                        "argon2id_test_placeholder",
                        userId,
                        UserStatus.ACTIVE.value(),
                        UserRole.MEMBER.value(),
                        AuthProvider.LOCAL.value(),
                        ts,
                        ts);
    }

    public static void seedProject(
            PgContext pg, String projectId, String ownerId, String name, Instant now) {
        Timestamp ts = Timestamp.from(now);
        pg.jdbc()
                .update(
                        "INSERT INTO projects (id, owner_id, name, description, created_at,"
                                + " updated_at) VALUES (?, ?, ?, '', ?, ?)",
                        projectId,
                        ownerId,
                        name,
                        ts,
                        ts);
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

    private static boolean isPostgresRequired() {
        return isRequired(REQUIRE_POSTGRES_PROPERTY, REQUIRE_POSTGRES_ENV)
                || "true".equalsIgnoreCase(System.getenv("CI"));
    }

    private static boolean isRequired(String sysProp, String envVar) {
        return Boolean.parseBoolean(System.getProperty(sysProp))
                || "true".equalsIgnoreCase(System.getenv(envVar));
    }
}
