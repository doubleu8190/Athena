package com.athena.knowledge;

import com.athena.common.ThrowingConsumer;
import static org.junit.jupiter.api.Assertions.fail;

import com.athena.access.mapper.ResourceVisibilityGrantMapper;
import com.athena.access.service.AccessPolicyService;
import com.athena.config.AthenaProperties;
import com.athena.config.TestProperties;
import com.athena.config.JacksonConfig;
import com.athena.config.properties.EmbeddingProperties;
import com.athena.config.properties.KnowledgeWorkerProperties;
import com.athena.config.properties.OcrProperties;
import com.athena.config.properties.QdrantProperties;
import com.athena.config.properties.RerankProperties;
import com.athena.config.properties.StorageProperties;
import com.athena.knowledge.client.QdrantClient;
import com.athena.knowledge.client.RemoteEmbeddingClient;
import com.athena.knowledge.client.RemoteRerankClient;
import com.athena.knowledge.client.RemoteRerankClient.RerankItem;
import com.athena.knowledge.controller.KnowledgeController;
import com.athena.knowledge.controller.ProjectKnowledgeController;
import com.athena.knowledge.mapper.KnowledgeBaseMapper;
import com.athena.knowledge.mapper.KnowledgeChunkMapper;
import com.athena.knowledge.mapper.KnowledgeDocumentMapper;
import com.athena.knowledge.mapper.KnowledgeDocumentVersionMapper;
import com.athena.knowledge.mapper.KnowledgeIndexStageMapper;
import com.athena.knowledge.mapper.KnowledgeJobMapper;
import com.athena.knowledge.mapper.KnowledgeRequestMapper;
import com.athena.knowledge.mapper.KnowledgeSourceMapper;
import com.athena.knowledge.mapper.ProjectKnowledgeBaseMapper;
import com.athena.knowledge.pipeline.ChineseTokenizer;
import com.athena.knowledge.pipeline.DocumentParserService;
import com.athena.knowledge.pipeline.DocumentParserService.OcrEngine;
import com.athena.knowledge.pipeline.TextChunker;
import com.athena.knowledge.service.KnowledgeDocumentService;
import com.athena.knowledge.service.KnowledgeIndexService;
import com.athena.knowledge.service.KnowledgeReindexService;
import com.athena.knowledge.service.KnowledgeSearchService;
import com.athena.knowledge.service.KnowledgeService;
import com.athena.knowledge.worker.KnowledgeSearchHookImpl;
import com.athena.knowledge.worker.KnowledgeWorkerScheduler;
import com.athena.llm.client.TokenCounter;
import com.athena.org.enums.DepartmentStatus;
import com.athena.org.mapper.DepartmentMapper;
import com.athena.org.mapper.DeptAdminScopeMapper;
import com.athena.org.mapper.UserDepartmentMapper;
import com.athena.org.mapper.UserMapper;
import com.athena.project.mapper.ProjectMapper;
import com.athena.project.service.ProjectService;
import com.athena.security.enums.AuthProvider;
import com.athena.security.enums.UserRole;
import com.athena.security.enums.UserStatus;
import com.athena.security.model.AuthContext;
import com.athena.security.model.AuthUser;
import com.athena.session.mapper.SessionMapper;
import com.athena.storage.ObjectStorageService;
import com.athena.web.GlobalExceptionHandler;
import com.baomidou.mybatisplus.annotation.DbType;
import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.config.GlobalConfig;
import com.baomidou.mybatisplus.core.handlers.MybatisEnumTypeHandler;
import com.baomidou.mybatisplus.extension.plugins.MybatisPlusInterceptor;
import com.baomidou.mybatisplus.extension.plugins.inner.PaginationInnerInterceptor;
import com.baomidou.mybatisplus.extension.spring.MybatisSqlSessionFactoryBean;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.minio.BucketExistsArgs;
import io.minio.MakeBucketArgs;
import io.minio.MinioClient;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Properties;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Function;
import javax.sql.DataSource;
import okhttp3.OkHttpClient;
import okhttp3.Request;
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
import org.springframework.core.env.PropertySource;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.io.ClassPathResource;
import org.springframework.http.converter.ByteArrayHttpMessageConverter;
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
 * knowledge 模块真实 PostgreSQL 隔离 Schema + 真实 Qdrant 隔离 Collection + 真实 MinIO +
 * 本地 JDK HttpServer（Embedding/Rerank）集成测试支撑类（0 Mock / 0 Proxy / 0 MockWebServer）。
 */
public final class KnowledgeIntegrationTestSupport {

    public static final Instant DEFAULT_NOW = Instant.parse("2026-06-01T00:00:00Z");
    public static final int DEFAULT_DIMENSIONS = 3;

    private static final ObjectMapper JSON = JacksonConfig.sharedJsonMapper();
    private static final String REQUIRE_POSTGRES_PROPERTY = "athena.it.require-postgres";
    private static final String REQUIRE_POSTGRES_ENV = "ATHENA_IT_REQUIRE_POSTGRES";
    private static final String REQUIRE_MINIO_PROPERTY = "athena.it.require-minio";
    private static final String REQUIRE_MINIO_ENV = "ATHENA_IT_REQUIRE_MINIO";
    private static final String REQUIRE_QDRANT_PROPERTY = "athena.it.require-qdrant";
    private static final String REQUIRE_QDRANT_ENV = "ATHENA_IT_REQUIRE_QDRANT";

    private KnowledgeIntegrationTestSupport() {}

    /**
     * 未启用 OCR 的真实 OcrEngine 实现。
     */
    public static final OcrEngine DISABLED_OCR =
            new OcrEngine() {
                @Override
                public List<com.athena.knowledge.model.KnowledgeModels.TextBlock> recognize(
                        byte[] imageBytes, String mediaType) {
                    return List.of();
                }

                @Override
                public boolean isEnabled() {
                    return false;
                }
            };

    /**
     * 基于 JDK HttpServer 的本地 Embedding 测试服务，支持确定性向量、故障注入与调用计数。
     */
    public static final class LocalEmbeddingServer implements AutoCloseable {

        private final HttpServer server;
        private final int dimensions;
        private final AtomicInteger requestCount = new AtomicInteger(0);
        private final AtomicBoolean alwaysFail = new AtomicBoolean(false);
        private final AtomicInteger failStatus = new AtomicInteger(500);
        private final AtomicReference<Function<String, float[]>> vectorFactory =
                new AtomicReference<>();

        public LocalEmbeddingServer(int dimensions) throws IOException {
            this.dimensions = dimensions;
            this.vectorFactory.set(text -> deterministicVector(text, dimensions));
            this.server = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
            this.server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
            this.server.createContext("/", this::handle);
            this.server.start();
        }

        public String baseUrl() {
            return "http://localhost:" + server.getAddress().getPort() + "/v1";
        }

        public int requestCount() {
            return requestCount.get();
        }

        public void resetRequestCount() {
            requestCount.set(0);
        }

        public void setAlwaysFail(boolean fail, int statusCode) {
            this.failStatus.set(statusCode);
            this.alwaysFail.set(fail);
        }

        public void setVectorFactory(Function<String, float[]> factory) {
            this.vectorFactory.set(factory);
        }

        private void handle(HttpExchange exchange) throws IOException {
            requestCount.incrementAndGet();
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            if (alwaysFail.get()) {
                writeJson(exchange, failStatus.get(), "{\"error\":\"simulated_embedding_failure\"}");
                return;
            }
            JsonNode root = JSON.readTree(body);
            JsonNode inputs = root.path("input");
            List<Map<String, Object>> data = new ArrayList<>();
            Function<String, float[]> factory = vectorFactory.get();
            if (inputs.isArray()) {
                for (int i = 0; i < inputs.size(); i++) {
                    float[] vec = factory.apply(inputs.get(i).asText());
                    data.add(Map.of("index", i, "embedding", vec));
                }
            } else {
                float[] vec = factory.apply(inputs.asText());
                data.add(Map.of("index", 0, "embedding", vec));
            }
            writeJson(exchange, 200, JSON.writeValueAsString(Map.of("data", data)));
        }

        public static float[] deterministicVector(String text, int dims) {
            float[] vec = new float[dims];
            vec[0] = 0.8f;
            if (dims > 1) {
                vec[1] = 0.5f;
            }
            if (dims > 2) {
                vec[2] = 0.3f;
            }
            return vec;
        }

        @Override
        public void close() {
            server.stop(0);
        }
    }

    /**
     * 基于 JDK HttpServer 的本地 Rerank 测试服务，支持自定义重排分数、故障注入与请求记录。
     */
    public static final class LocalRerankServer implements AutoCloseable {

        private final HttpServer server;
        private final AtomicInteger requestCount = new AtomicInteger(0);
        private final AtomicBoolean alwaysFail = new AtomicBoolean(false);
        private final AtomicInteger failStatus = new AtomicInteger(503);
        private final AtomicReference<List<String>> lastDocuments = new AtomicReference<>(List.of());
        private final AtomicReference<Function<List<String>, List<RerankItem>>> scorer =
                new AtomicReference<>(
                        docs -> {
                            List<RerankItem> items = new ArrayList<>(docs.size());
                            for (int i = 0; i < docs.size(); i++) {
                                items.add(new RerankItem(i, Math.max(0.1, 0.95 - i * 0.1)));
                            }
                            return items;
                        });

        public LocalRerankServer() throws IOException {
            this.server = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
            this.server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
            this.server.createContext("/", this::handle);
            this.server.start();
        }

        public String baseUrl() {
            return "http://localhost:" + server.getAddress().getPort() + "/v1";
        }

        public int requestCount() {
            return requestCount.get();
        }

        public List<String> lastDocuments() {
            return lastDocuments.get();
        }

        public void setAlwaysFail(boolean fail, int statusCode) {
            this.failStatus.set(statusCode);
            this.alwaysFail.set(fail);
        }

        public void setScorer(Function<List<String>, List<RerankItem>> scorer) {
            this.scorer.set(scorer);
        }

        private void handle(HttpExchange exchange) throws IOException {
            requestCount.incrementAndGet();
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            JsonNode root = JSON.readTree(body);
            List<String> docs = new ArrayList<>();
            root.path("documents").forEach(n -> docs.add(n.asText()));
            lastDocuments.set(List.copyOf(docs));
            if (alwaysFail.get()) {
                writeJson(exchange, failStatus.get(), "{\"error\":\"simulated_rerank_failure\"}");
                return;
            }
            List<RerankItem> items = scorer.get().apply(docs);
            List<Map<String, Object>> results = new ArrayList<>(items.size());
            for (RerankItem item : items) {
                results.add(
                        Map.of(
                                "index", item.index(),
                                "relevance_score", item.relevanceScore()));
            }
            writeJson(exchange, 200, JSON.writeValueAsString(Map.of("results", results)));
        }

        @Override
        public void close() {
            server.stop(0);
        }
    }

    public static final class KnowledgePropsHolder {
        public AthenaProperties root = new AthenaProperties();
        public TestProperties.EmbeddingBuilder embedding = TestProperties.embedding();
        public TestProperties.QdrantBuilder qdrant = TestProperties.qdrant();
        public TestProperties.RerankBuilder rerank = TestProperties.rerank();
        public TestProperties.KnowledgeWorkerBuilder knowledgeWorker = TestProperties.knowledgeWorker();
    }

    public record KnowledgeContext(
            DataSource dataSource,
            JdbcTemplate jdbc,
            Clock clock,
            TransactionTemplate transactionTemplate,
            AthenaProperties properties,
            EmbeddingProperties embeddingProperties,
            QdrantProperties qdrantProperties,
            KnowledgeWorkerProperties knowledgeWorkerProperties,
            OkHttpClient okHttpClient,
            ObjectStorageService objectStorageService,
            QdrantClient qdrantClient,
            RemoteEmbeddingClient embeddingClient,
            RemoteRerankClient rerankClient,
            LocalEmbeddingServer embeddingServer,
            LocalRerankServer rerankServer,
            ChineseTokenizer tokenizer,
            DocumentParserService documentParserService,
            TextChunker textChunker,
            AccessPolicyService accessPolicyService,
            ProjectService projectService,
            KnowledgeBaseMapper baseMapper,
            KnowledgeDocumentMapper documentMapper,
            KnowledgeDocumentVersionMapper versionMapper,
            KnowledgeJobMapper jobMapper,
            KnowledgeSourceMapper sourceMapper,
            KnowledgeChunkMapper chunkMapper,
            KnowledgeIndexStageMapper stageMapper,
            KnowledgeRequestMapper requestMapper,
            ProjectKnowledgeBaseMapper projectKnowledgeMapper,
            KnowledgeService knowledgeService,
            KnowledgeDocumentService documentService,
            KnowledgeIndexService indexService,
            KnowledgeReindexService reindexService,
            KnowledgeSearchService searchService,
            KnowledgeSearchHookImpl searchHook,
            KnowledgeWorkerScheduler workerScheduler,
            MockMvc mockMvc) {

        public KnowledgeSearchService searchServiceWith(
                QdrantClient customQdrant,
                RemoteEmbeddingClient customEmbedding,
                RemoteRerankClient customRerank) {
            return new KnowledgeSearchService(
                    knowledgeService,
                    baseMapper,
                    chunkMapper,
                    tokenizer,
                    customEmbedding != null ? customEmbedding : embeddingClient,
                    new TokenCounter(),
                    knowledgeWorkerProperties,
                    customRerank != null ? customRerank : rerankClient,
                    customQdrant != null ? customQdrant : qdrantClient, null);
        }

        public KnowledgeWorkerScheduler workerWith(
                QdrantClient customQdrant,
                RemoteEmbeddingClient customEmbedding,
                ObjectStorageService customStorage,
                KnowledgeIndexService customIndexService) {
            QdrantClient effectiveQdrant = customQdrant != null ? customQdrant : qdrantClient;
            RemoteEmbeddingClient effectiveEmbedding =
                    customEmbedding != null ? customEmbedding : embeddingClient;
            ObjectStorageService effectiveStorage =
                    customStorage != null ? customStorage : objectStorageService;
            KnowledgeIndexService effectiveIndex =
                    customIndexService != null
                            ? customIndexService
                            : new KnowledgeIndexService(
                                    chunkMapper,
                                    stageMapper,
                                    effectiveQdrant,
                                    effectiveEmbedding,
                                    tokenizer);
            return new KnowledgeWorkerScheduler(
                    jobMapper,
                    baseMapper,
                    documentMapper,
                    versionMapper,
                    sourceMapper,
                    chunkMapper,
                    effectiveStorage,
                    documentParserService,
                    textChunker,
                    effectiveEmbedding,
                    transactionTemplate,
                    knowledgeWorkerProperties,
                    effectiveQdrant,
                    stageMapper,
                    effectiveIndex,
                    knowledgeService);
        }
    }

    @Configuration
    @EnableTransactionManagement(proxyTargetClass = true)
    static class KnowledgeSpringConfig {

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
        KnowledgeService knowledgeService(
                KnowledgeBaseMapper baseMapper,
                KnowledgeDocumentMapper documentMapper,
                KnowledgeJobMapper jobMapper,
                ProjectKnowledgeBaseMapper projectKnowledgeMapper,
                AccessPolicyService accessPolicyService,
                ProjectService projectService,
                Clock clock) {
            return new KnowledgeService(
                    baseMapper,
                    documentMapper,
                    jobMapper,
                    projectKnowledgeMapper,
                    accessPolicyService,
                    projectService,
                    clock);
        }

        @Bean
        DocumentParserService documentParserService(OcrProperties ocrProperties) {
            return new DocumentParserService(DISABLED_OCR, ocrProperties);
        }

        @Bean
        KnowledgeDocumentService knowledgeDocumentService(
                KnowledgeService knowledgeService,
                KnowledgeSourceMapper sourceMapper,
                KnowledgeDocumentMapper documentMapper,
                KnowledgeDocumentVersionMapper versionMapper,
                KnowledgeChunkMapper chunkMapper,
                KnowledgeJobMapper jobMapper,
                KnowledgeRequestMapper requestMapper,
                ObjectStorageService objectStorageService,
                DocumentParserService documentParserService,
                RemoteEmbeddingClient embeddingClient,
                TransactionTemplate transactionTemplate,
                Clock clock) {
            return new KnowledgeDocumentService(
                    knowledgeService,
                    sourceMapper,
                    documentMapper,
                    versionMapper,
                    jobMapper,
                    requestMapper,
                    objectStorageService,
                    documentParserService,
                    embeddingClient,
                    new com.athena.knowledge.service.KnowledgeDocumentQueryService(
                            knowledgeService, sourceMapper, documentMapper, versionMapper, chunkMapper, objectStorageService),
                    transactionTemplate,
                    clock);
        }

        @Bean
        ChineseTokenizer chineseTokenizer() {
            return new ChineseTokenizer();
        }

        @Bean
        TextChunker textChunker() {
            return new TextChunker(new TokenCounter());
        }

        @Bean
        KnowledgeIndexService knowledgeIndexService(
                KnowledgeChunkMapper chunkMapper,
                KnowledgeIndexStageMapper stageMapper,
                QdrantClient qdrantClient,
                RemoteEmbeddingClient embeddingClient,
                ChineseTokenizer tokenizer) {
            return new KnowledgeIndexService(
                    chunkMapper, stageMapper, qdrantClient, embeddingClient, tokenizer);
        }

        @Bean
        KnowledgeSearchService knowledgeSearchService(
                KnowledgeService knowledgeService,
                KnowledgeBaseMapper baseMapper,
                KnowledgeChunkMapper chunkMapper,
                ChineseTokenizer tokenizer,
                RemoteEmbeddingClient embeddingClient,
                KnowledgeWorkerProperties workerProperties,
                RemoteRerankClient rerankClient,
                QdrantClient qdrantClient) {
            return new KnowledgeSearchService(
                    knowledgeService,
                    baseMapper,
                    chunkMapper,
                    tokenizer,
                    embeddingClient,
                    new TokenCounter(),
                    workerProperties,
                    rerankClient,
                    qdrantClient, null);
        }

        @Bean
        KnowledgeSearchHookImpl knowledgeSearchHook(KnowledgeSearchService searchService) {
            return new KnowledgeSearchHookImpl(searchService);
        }
    }

    public static void withIsolatedPg(String prefix, ThrowingConsumer<KnowledgeContext> action) throws Exception {
        withIsolatedEnvironment(prefix, false, false, false, null, action);
    }

    public static void withIsolatedPgAndQdrant(
            String prefix,
            boolean enableRerank,
            Consumer<KnowledgePropsHolder> customizer,
            ThrowingConsumer<KnowledgeContext> action)
            throws Exception {
        withIsolatedEnvironment(prefix, false, true, enableRerank, customizer, action);
    }

    public static void withIsolatedFullStack(
            String prefix,
            boolean enableRerank,
            Consumer<KnowledgePropsHolder> customizer,
            ThrowingConsumer<KnowledgeContext> action)
            throws Exception {
        withIsolatedEnvironment(prefix, true, true, enableRerank, customizer, action);
    }

    private static void withIsolatedEnvironment(
            String prefix,
            boolean requireMinio,
            boolean requireQdrant,
            boolean enableRerank,
            Consumer<KnowledgePropsHolder> customizer,
            ThrowingConsumer<KnowledgeContext> action)
            throws Exception {
        DbConnectionInfo db = loadDbConnectionInfo();
        if (!ensurePostgresReachable(db.url(), db.user(), db.password())) {
            return;
        }
        StorageProperties storageProps = requireMinio ? probeMinioOrSkip() : StorageProperties.defaults();
        if (requireMinio && storageProps == null) {
            return;
        }
        QdrantProperties baseQdrantProps = loadQdrantProperties();
        if (requireQdrant && !ensureQdrantReachable(baseQdrantProps)) {
            return;
        }

        DriverManagerDataSource adminDs =
                new DriverManagerDataSource(db.url(), db.user(), db.password());
        JdbcTemplate adminJdbc = new JdbcTemplate(adminDs);
        String schema = prefix + "_" + UUID.randomUUID().toString().replace("-", "");
        String qdrantCollection = "kb_it_" + UUID.randomUUID().toString().replace("-", "");
        adminJdbc.execute("CREATE SCHEMA " + schema);

        OkHttpClient okHttpClient = new OkHttpClient();
        ObjectStorageService objectStorageService = new ObjectStorageService(storageProps);
        JdbcTemplate jdbc = null;

        try (LocalEmbeddingServer embeddingServer = new LocalEmbeddingServer(DEFAULT_DIMENSIONS);
                LocalRerankServer rerankServer = new LocalRerankServer()) {
            String sep = db.url().contains("?") ? "&" : "?";
            DriverManagerDataSource ds =
                    new DriverManagerDataSource(
                            db.url() + sep + "currentSchema=" + schema + ",public",
                            db.user(),
                            db.password());
            jdbc = new JdbcTemplate(ds);
            Flyway.configure()
                    .dataSource(ds)
                    .schemas(schema)
                    .defaultSchema(schema)
                    .locations("classpath:db/migration")
                    .load()
                    .migrate();

            SqlSessionTemplate sqlSession = createSqlSession(ds);
            KnowledgePropsHolder holder = new KnowledgePropsHolder();
            holder.embedding
                    .baseUrl(embeddingServer.baseUrl())
                    .model("test-embed")
                    .dimensions(DEFAULT_DIMENSIONS)
                    .timeoutSeconds(10);
            holder.qdrant
                    .url(baseQdrantProps.url())
                    .apiKey(baseQdrantProps.apiKey())
                    .collection(qdrantCollection)
                    .timeoutSeconds(10);
            holder.knowledgeWorker
                    .workerConcurrency(2)
                    .ownerConcurrency(2)
                    .semanticMinScore(0.0);
            if (enableRerank) {
                holder.rerank
                        .baseUrl(rerankServer.baseUrl())
                        .model("test-rerank")
                        .candidateLimit(32)
                        .minScore(0.2)
                        .timeoutSeconds(10);
            } else {
                holder.rerank.baseUrl("");
            }
            if (customizer != null) {
                customizer.accept(holder);
            }
            AthenaProperties properties = holder.root;
            EmbeddingProperties embeddingProperties = holder.embedding.build();
            QdrantProperties qdrantProperties = holder.qdrant.build();
            RerankProperties rerankProperties = holder.rerank.build();
            KnowledgeWorkerProperties knowledgeWorkerProperties = holder.knowledgeWorker.build();

            Clock clock = Clock.systemUTC();
            QdrantClient qdrantClient =
                    new QdrantClient(qdrantProperties, embeddingProperties, okHttpClient);
            RemoteEmbeddingClient embeddingClient =
                    new RemoteEmbeddingClient(embeddingProperties, okHttpClient);
            RemoteRerankClient rerankClient =
                    new RemoteRerankClient(
                            rerankProperties,
                            okHttpClient,
                            new org.springframework.beans.factory.support.StaticListableBeanFactory()
                                    .getBeanProvider(io.micrometer.core.instrument.MeterRegistry.class));

            try (AnnotationConfigApplicationContext appCtx =
                    new AnnotationConfigApplicationContext()) {
                appCtx.registerBean(DataSource.class, () -> ds);
                appCtx.registerBean(Clock.class, () -> clock);
                appCtx.registerBean(AthenaProperties.class, () -> properties);
                appCtx.registerBean(EmbeddingProperties.class, () -> embeddingProperties);
                appCtx.registerBean(QdrantProperties.class, () -> qdrantProperties);
                appCtx.registerBean(RerankProperties.class, () -> rerankProperties);
                appCtx.registerBean(OcrProperties.class, OcrProperties::defaults);
                appCtx.registerBean(
                        KnowledgeWorkerProperties.class, () -> knowledgeWorkerProperties);
                appCtx.registerBean(OkHttpClient.class, () -> okHttpClient);
                appCtx.registerBean(ObjectStorageService.class, () -> objectStorageService);
                appCtx.registerBean(QdrantClient.class, () -> qdrantClient);
                appCtx.registerBean(RemoteEmbeddingClient.class, () -> embeddingClient);
                appCtx.registerBean(RemoteRerankClient.class, () -> rerankClient);
                registerMappers(appCtx, sqlSession);
                appCtx.register(KnowledgeSpringConfig.class);
                appCtx.refresh();

                KnowledgeService knowledgeService = appCtx.getBean(KnowledgeService.class);
                KnowledgeDocumentService documentService =
                        appCtx.getBean(KnowledgeDocumentService.class);
                KnowledgeSearchService searchService = appCtx.getBean(KnowledgeSearchService.class);
                KnowledgeReindexService reindexService =
                        new KnowledgeReindexService(
                                jdbc,
                                qdrantClient,
                                embeddingClient,
                                appCtx.getBean(ChineseTokenizer.class));
                KnowledgeWorkerScheduler workerScheduler =
                        new KnowledgeWorkerScheduler(
                                appCtx.getBean(KnowledgeJobMapper.class),
                                appCtx.getBean(KnowledgeBaseMapper.class),
                                appCtx.getBean(KnowledgeDocumentMapper.class),
                                appCtx.getBean(KnowledgeDocumentVersionMapper.class),
                                appCtx.getBean(KnowledgeSourceMapper.class),
                                appCtx.getBean(KnowledgeChunkMapper.class),
                                objectStorageService,
                                appCtx.getBean(DocumentParserService.class),
                                appCtx.getBean(TextChunker.class),
                                embeddingClient,
                                appCtx.getBean(TransactionTemplate.class),
                                knowledgeWorkerProperties,
                                qdrantClient,
                                appCtx.getBean(KnowledgeIndexStageMapper.class),
                                appCtx.getBean(KnowledgeIndexService.class),
                                knowledgeService);

                MockMvc mockMvc =
                        buildKnowledgeMockMvc(
                                knowledgeService,
                                documentService,
                                searchService,
                                knowledgeWorkerProperties);

                KnowledgeContext ctx =
                        new KnowledgeContext(
                                ds,
                                jdbc,
                                clock,
                                appCtx.getBean(TransactionTemplate.class),
                                properties,
                                embeddingProperties,
                                qdrantProperties,
                                knowledgeWorkerProperties,
                                okHttpClient,
                                objectStorageService,
                                qdrantClient,
                                embeddingClient,
                                rerankClient,
                                embeddingServer,
                                rerankServer,
                                appCtx.getBean(ChineseTokenizer.class),
                                appCtx.getBean(DocumentParserService.class),
                                appCtx.getBean(TextChunker.class),
                                appCtx.getBean(AccessPolicyService.class),
                                appCtx.getBean(ProjectService.class),
                                appCtx.getBean(KnowledgeBaseMapper.class),
                                appCtx.getBean(KnowledgeDocumentMapper.class),
                                appCtx.getBean(KnowledgeDocumentVersionMapper.class),
                                appCtx.getBean(KnowledgeJobMapper.class),
                                appCtx.getBean(KnowledgeSourceMapper.class),
                                appCtx.getBean(KnowledgeChunkMapper.class),
                                appCtx.getBean(KnowledgeIndexStageMapper.class),
                                appCtx.getBean(KnowledgeRequestMapper.class),
                                appCtx.getBean(ProjectKnowledgeBaseMapper.class),
                                knowledgeService,
                                documentService,
                                appCtx.getBean(KnowledgeIndexService.class),
                                reindexService,
                                searchService,
                                appCtx.getBean(KnowledgeSearchHookImpl.class),
                                workerScheduler,
                                mockMvc);
                try {
                    action.accept(ctx);
                } finally {
                    workerScheduler.stop();
                }
            }
        } finally {
            if (requireMinio) {
                cleanupUploadedObjects(jdbc, objectStorageService);
            }
            if (requireQdrant) {
                deleteQdrantCollection(okHttpClient, baseQdrantProps, qdrantCollection);
            }
            okHttpClient.dispatcher().executorService().shutdown();
            okHttpClient.connectionPool().evictAll();
            adminJdbc.execute("DROP SCHEMA IF EXISTS " + schema + " CASCADE");
        }
    }

    public static MockMvc buildKnowledgeMockMvc(
            KnowledgeService knowledgeService,
            KnowledgeDocumentService documentService,
            KnowledgeSearchService searchService,
            KnowledgeWorkerProperties workerProperties) {
        ObjectMapper mapper =
                JacksonConfig.sharedJsonMapper()
                        .copy()
                        .setPropertyNamingStrategy(PropertyNamingStrategies.SNAKE_CASE)
                        .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
        return MockMvcBuilders.standaloneSetup(
                        new KnowledgeController(
                                knowledgeService, documentService, searchService, workerProperties),
                        new ProjectKnowledgeController(knowledgeService))
                .setControllerAdvice(new GlobalExceptionHandler())
                .setMessageConverters(
                        new ByteArrayHttpMessageConverter(),
                        new MappingJackson2HttpMessageConverter(mapper))
                .build();
    }

    public static AuthContext seedUser(
            JdbcTemplate jdbc, String userId, UserRole role, Instant now) {
        Timestamp ts = Timestamp.from(now);
        jdbc.update(
                "INSERT INTO users (id, email, password_hash, display_name, status, role,"
                        + " auth_provider, created_at, updated_at)"
                        + " VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)"
                        + " ON CONFLICT (id) DO NOTHING",
                userId,
                userId + "@corp.com",
                "argon2id_test_placeholder",
                "User " + userId,
                UserStatus.ACTIVE.value(),
                role.value(),
                AuthProvider.LOCAL.value(),
                ts,
                ts);
        return new AuthContext(
                new AuthUser(
                        userId,
                        userId + "@corp.com",
                        "User " + userId,
                        UserStatus.ACTIVE,
                        role,
                        AuthProvider.LOCAL,
                        null,
                        null,
                        now,
                        now),
                "ses_" + userId);
    }

    public static void seedDepartment(JdbcTemplate jdbc, String deptId, String name, Instant now) {
        Timestamp ts = Timestamp.from(now);
        jdbc.update(
                "INSERT INTO departments (id, external_id, parent_id, name, path, sort_order,"
                        + " status, created_at, updated_at)"
                        + " VALUES (?, ?, NULL, ?, ?, 0, ?, ?, ?)"
                        + " ON CONFLICT (id) DO NOTHING",
                deptId,
                "ext_" + deptId,
                name,
                "/" + deptId + "/",
                DepartmentStatus.ACTIVE.value(),
                ts,
                ts);
    }

    public static void seedUserDepartment(
            JdbcTemplate jdbc, String userId, String deptId, boolean primary) {
        jdbc.update(
                "INSERT INTO user_departments (user_id, department_id, primary_department)"
                        + " VALUES (?, ?, ?) ON CONFLICT DO NOTHING",
                userId,
                deptId,
                primary);
    }

    public static void seedDeptAdminScope(
            JdbcTemplate jdbc, String userId, String deptId, Instant now) {
        jdbc.update(
                "INSERT INTO dept_admin_scopes (user_id, department_id, include_subdepartments,"
                        + " created_at) VALUES (?, ?, true, ?)"
                        + " ON CONFLICT DO NOTHING",
                userId,
                deptId,
                Timestamp.from(now));
    }

    public static void seedProject(
            JdbcTemplate jdbc, String projectId, String ownerId, String name, Instant now) {
        Timestamp ts = Timestamp.from(now);
        jdbc.update(
                "INSERT INTO projects (id, owner_id, name, description, created_at, updated_at)"
                        + " VALUES (?, ?, ?, '', ?, ?) ON CONFLICT (id) DO NOTHING",
                projectId,
                ownerId,
                name,
                ts,
                ts);
    }

    public static void seedActiveDocumentWithChunk(
            JdbcTemplate jdbc,
            String baseId,
            String docId,
            String verId,
            String chunkId,
            String ownerId,
            String title,
            String content,
            int ordinal,
            String locatorJson,
            String profileId,
            Instant now) {
        Timestamp ts = Timestamp.from(now);
        jdbc.update(
                "INSERT INTO knowledge_documents (id, owner_id, knowledge_base_id, title,"
                        + " active_version_id, created_at, updated_at)"
                        + " VALUES (?, ?, ?, ?, ?, ?, ?)"
                        + " ON CONFLICT (id) DO NOTHING",
                docId,
                ownerId,
                baseId,
                title,
                verId,
                ts,
                ts);
        jdbc.update(
                "INSERT INTO knowledge_document_versions (id, document_id, owner_id, source_text,"
                        + " content_sha256, embedding_profile_id, status, warnings, chunk_count,"
                        + " created_at, completed_at)"
                        + " VALUES (?, ?, ?, ?, ?, ?, 'ready', '[]'::jsonb, 1, ?, ?)"
                        + " ON CONFLICT (id) DO NOTHING",
                verId,
                docId,
                ownerId,
                content,
                "sha_" + verId,
                profileId,
                ts,
                ts);
        jdbc.update(
                "INSERT INTO knowledge_chunks (id, document_id, version_id, ordinal, content,"
                        + " locator, token_count)"
                        + " VALUES (?, ?, ?, ?, ?, CAST(? AS jsonb), 16)"
                        + " ON CONFLICT (id) DO NOTHING",
                chunkId,
                docId,
                verId,
                ordinal,
                content,
                locatorJson);
    }

    public static void awaitJobState(
            JdbcTemplate jdbc, String kind, String targetId, String expectedState)
            throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
        AtomicReference<String> last = new AtomicReference<>();
        while (System.nanoTime() < deadline) {
            List<String> states =
                    jdbc.queryForList(
                            "SELECT status FROM knowledge_jobs WHERE kind=? AND target_id=?"
                                    + " ORDER BY updated_at DESC, created_at DESC LIMIT 1",
                            String.class,
                            kind,
                            targetId);
            if (!states.isEmpty()) {
                last.set(states.get(0));
                if (expectedState.equals(states.get(0))) {
                    return;
                }
            }
            Thread.sleep(50);
        }
        throw new AssertionError(
                "Timed out waiting for "
                        + kind
                        + " "
                        + targetId
                        + " -> "
                        + expectedState
                        + ", last="
                        + last.get());
    }

    private static void registerMappers(
            AnnotationConfigApplicationContext appCtx, SqlSessionTemplate sqlSession) {
        appCtx.registerBean(UserMapper.class, () -> sqlSession.getMapper(UserMapper.class));
        appCtx.registerBean(
                DepartmentMapper.class, () -> sqlSession.getMapper(DepartmentMapper.class));
        appCtx.registerBean(
                UserDepartmentMapper.class, () -> sqlSession.getMapper(UserDepartmentMapper.class));
        appCtx.registerBean(
                DeptAdminScopeMapper.class, () -> sqlSession.getMapper(DeptAdminScopeMapper.class));
        appCtx.registerBean(
                ResourceVisibilityGrantMapper.class,
                () -> sqlSession.getMapper(ResourceVisibilityGrantMapper.class));
        appCtx.registerBean(ProjectMapper.class, () -> sqlSession.getMapper(ProjectMapper.class));
        appCtx.registerBean(SessionMapper.class, () -> sqlSession.getMapper(SessionMapper.class));
        appCtx.registerBean(
                KnowledgeBaseMapper.class, () -> sqlSession.getMapper(KnowledgeBaseMapper.class));
        appCtx.registerBean(
                KnowledgeDocumentMapper.class,
                () -> sqlSession.getMapper(KnowledgeDocumentMapper.class));
        appCtx.registerBean(
                KnowledgeDocumentVersionMapper.class,
                () -> sqlSession.getMapper(KnowledgeDocumentVersionMapper.class));
        appCtx.registerBean(
                KnowledgeJobMapper.class, () -> sqlSession.getMapper(KnowledgeJobMapper.class));
        appCtx.registerBean(
                KnowledgeSourceMapper.class,
                () -> sqlSession.getMapper(KnowledgeSourceMapper.class));
        appCtx.registerBean(
                KnowledgeChunkMapper.class, () -> sqlSession.getMapper(KnowledgeChunkMapper.class));
        appCtx.registerBean(
                KnowledgeIndexStageMapper.class,
                () -> sqlSession.getMapper(KnowledgeIndexStageMapper.class));
        appCtx.registerBean(
                KnowledgeRequestMapper.class,
                () -> sqlSession.getMapper(KnowledgeRequestMapper.class));
        appCtx.registerBean(
                ProjectKnowledgeBaseMapper.class,
                () -> sqlSession.getMapper(ProjectKnowledgeBaseMapper.class));
    }

    private static SqlSessionTemplate createSqlSession(DataSource ds) throws Exception {
        MybatisConfiguration configuration = new MybatisConfiguration();
        configuration.setMapUnderscoreToCamelCase(true);
        configuration.setDefaultEnumTypeHandler(MybatisEnumTypeHandler.class);
        for (Class<?> mapper :
                List.of(
                        UserMapper.class,
                        DepartmentMapper.class,
                        UserDepartmentMapper.class,
                        DeptAdminScopeMapper.class,
                        ResourceVisibilityGrantMapper.class,
                        ProjectMapper.class,
                        SessionMapper.class,
                        KnowledgeBaseMapper.class,
                        KnowledgeDocumentMapper.class,
                        KnowledgeDocumentVersionMapper.class,
                        KnowledgeJobMapper.class,
                        KnowledgeSourceMapper.class,
                        KnowledgeChunkMapper.class,
                        KnowledgeIndexStageMapper.class,
                        KnowledgeRequestMapper.class,
                        ProjectKnowledgeBaseMapper.class)) {
            configuration.addMapper(mapper);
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

    private static void writeJson(HttpExchange exchange, int status, String json)
            throws IOException {
        byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream os = exchange.getResponseBody()) {
            os.write(bytes);
        }
    }

    private record DbConnectionInfo(String url, String user, String password) {}

    private static DbConnectionInfo loadDbConnectionInfo() {
        YamlPropertiesFactoryBean yaml = new YamlPropertiesFactoryBean();
        yaml.setResources(new ClassPathResource("application.yml"));
        Properties defaults = Objects.requireNonNull(yaml.getObject());
        StandardEnvironment env = new StandardEnvironment();
        String baseUrl = env.resolvePlaceholders(defaults.getProperty("spring.datasource.url"));
        String user = env.resolvePlaceholders(defaults.getProperty("spring.datasource.username"));
        String pass = env.resolvePlaceholders(defaults.getProperty("spring.datasource.password"));
        return new DbConnectionInfo(baseUrl, user, pass);
    }

    private static QdrantProperties loadQdrantProperties() throws IOException {
        StandardEnvironment env = new StandardEnvironment();
        List<PropertySource<?>> yamlSources =
                new YamlPropertySourceLoader()
                        .load("application.yml", new ClassPathResource("application.yml"));
        for (PropertySource<?> source : yamlSources) {
            env.getPropertySources().addLast(source);
        }
        return Binder.get(env).bind("athena.qdrant", QdrantProperties.class).orElseGet(QdrantProperties::defaults);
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
            if (isRequired(REQUIRE_POSTGRES_PROPERTY, REQUIRE_POSTGRES_ENV)) {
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
        StandardEnvironment env = new StandardEnvironment();
        List<PropertySource<?>> yamlSources =
                new YamlPropertySourceLoader()
                        .load("application.yml", new ClassPathResource("application.yml"));
        for (PropertySource<?> source : yamlSources) {
            env.getPropertySources().addLast(source);
        }
        StorageProperties storageProps =
                Binder.get(env).bind("athena.storage", StorageProperties.class).orElseGet(StorageProperties::defaults);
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
                if (isRequired(REQUIRE_MINIO_PROPERTY, REQUIRE_MINIO_ENV)) {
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

    private static boolean ensureQdrantReachable(QdrantProperties qdrantProps) {
        String baseUrl = qdrantProps.url().replaceAll("/+$", "");
        OkHttpClient probeHttp =
                new OkHttpClient.Builder()
                        .connectTimeout(Duration.ofSeconds(2))
                        .readTimeout(Duration.ofSeconds(3))
                        .build();
        try {
            Request.Builder req = new Request.Builder().url(baseUrl + "/collections").get();
            if (qdrantProps.apiKey() != null && !qdrantProps.apiKey().isBlank()) {
                req.header("api-key", qdrantProps.apiKey());
            }
            try (var resp = probeHttp.newCall(req.build()).execute()) {
                if (resp.isSuccessful()) {
                    return true;
                }
                throw new IOException("HTTP " + resp.code());
            }
        } catch (Exception e) {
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
        } finally {
            probeHttp.dispatcher().executorService().shutdown();
            probeHttp.connectionPool().evictAll();
        }
    }

    private static void deleteQdrantCollection(
            OkHttpClient http, QdrantProperties qdrantProps, String collection) {
        try {
            String baseUrl = qdrantProps.url().replaceAll("/+$", "");
            Request.Builder req =
                    new Request.Builder()
                            .url(baseUrl + "/collections/" + collection)
                            .delete();
            if (qdrantProps.apiKey() != null && !qdrantProps.apiKey().isBlank()) {
                req.header("api-key", qdrantProps.apiKey());
            }
            try (var ignored = http.newCall(req.build()).execute()) {
                // ignore response
            }
        } catch (Exception ignored) {
        }
    }

    private static void cleanupUploadedObjects(
            JdbcTemplate jdbc, ObjectStorageService objectStorageService) {
        if (jdbc == null) {
            return;
        }
        try {
            List<String> keys =
                    jdbc.queryForList(
                            "SELECT object_key FROM knowledge_sources WHERE object_key IS NOT NULL",
                            String.class);
            for (String key : keys) {
                if (key != null && !key.isBlank()) {
                    try {
                        objectStorageService.delete(key);
                    } catch (Exception ignored) {
                    }
                }
            }
        } catch (Exception ignored) {
        }
    }

    private static boolean isRequired(String sysProp, String envVar) {
        return Boolean.parseBoolean(System.getProperty(sysProp))
                || "true".equalsIgnoreCase(System.getenv(envVar))
                || "true".equalsIgnoreCase(System.getenv("CI"));
    }
}
