package com.athena.run.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.request;

import com.athena.common.ThrowingTriConsumer;
import com.athena.config.JacksonConfig;
import com.athena.config.properties.RunStreamProperties;
import com.athena.config.typehandler.JsonbListMapTypeHandler;
import com.athena.config.typehandler.JsonbMapTypeHandler;
import com.athena.config.typehandler.StringArrayTypeHandler;
import com.athena.graph.checkpoint.enums.GraphRunStatus;
import com.athena.graph.checkpoint.mapper.GraphRunMapper;
import com.athena.graph.checkpoint.mapper.InterruptTicketMapper;
import com.athena.graph.checkpoint.typehandler.ChannelVersionsTypeHandler;
import com.athena.graph.checkpoint.typehandler.NextFrontierTypeHandler;
import com.athena.graph.checkpoint.typehandler.VersionsSeenTypeHandler;
import com.athena.session.mapper.SessionMapper;
import com.athena.session.service.SessionAccessService;
import com.baomidou.mybatisplus.annotation.DbType;
import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.config.GlobalConfig;
import com.baomidou.mybatisplus.core.handlers.MybatisEnumTypeHandler;
import com.baomidou.mybatisplus.extension.plugins.MybatisPlusInterceptor;
import com.baomidou.mybatisplus.extension.plugins.inner.PaginationInnerInterceptor;
import com.baomidou.mybatisplus.extension.spring.MybatisSqlSessionFactoryBean;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletOutputStream;
import jakarta.servlet.WriteListener;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpServletResponseWrapper;
import java.io.IOException;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.Objects;
import java.util.Properties;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;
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
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

class RunStreamServicePgIntegrationTest {

    @Test
    void usesUnboundedTimeoutByDefaultAndClosesOnTerminalAndWaitingStatuses() throws Exception {
        withIsolatedSchema(
                "athena_run_stream",
                (jdbc, tx, sqlSession) -> {
                    seedGraphRun(
                            jdbc,
                            "u_rs",
                            "s_rs",
                            "t_rs",
                            "gv_rs",
                            "br_rs",
                            "r_done",
                            GraphRunStatus.COMPLETED);
                    seedGraphRunRowOnly(
                            jdbc,
                            "u_rs",
                            "s_rs",
                            "t_rs",
                            "gv_rs",
                            "br_rs",
                            "r_wait",
                            GraphRunStatus.WAITING_FOR_INTERACTION);

                    RunStreamNotificationHub hub = new RunStreamNotificationHub();
                    RunStreamService service =
                            buildService(sqlSession, hub, RunStreamProperties.defaults());

                    AtomicReference<SseEmitter> doneRef = new AtomicReference<>();
                    MockMvc doneMvc =
                            buildMockMvc(
                                    () -> {
                                        SseEmitter emitter =
                                                service.streamRun(
                                                        "s_rs", "u_rs", "r_done", null, null, false);
                                        doneRef.set(emitter);
                                        return emitter;
                                    },
                                    false);
                    MvcResult doneStart =
                            doneMvc.perform(get("/sse")).andExpect(request().asyncStarted()).andReturn();
                    assertEquals(0L, doneRef.get().getTimeout());
                    doneStart.getAsyncResult(3_000L);
                    String doneBody =
                            doneMvc.perform(asyncDispatch(doneStart))
                                    .andReturn()
                                    .getResponse()
                                    .getContentAsString();
                    awaitCondition(
                            () -> hub.activeSubscriberCount() == 0,
                            2_000L,
                            "terminal subscriber should close");
                    assertTrue(doneBody.contains("run_completed"), "expected run_completed snapshot");

                    AtomicReference<SseEmitter> waitRef = new AtomicReference<>();
                    MockMvc waitMvc =
                            buildMockMvc(
                                    () -> {
                                        SseEmitter emitter =
                                                service.streamRunById(
                                                        "u_rs", "r_wait", null, null, false);
                                        waitRef.set(emitter);
                                        return emitter;
                                    },
                                    false);
                    MvcResult waitStart =
                            waitMvc.perform(get("/sse")).andExpect(request().asyncStarted()).andReturn();
                    assertEquals(0L, waitRef.get().getTimeout());
                    waitStart.getAsyncResult(3_000L);
                    String waitBody =
                            waitMvc.perform(asyncDispatch(waitStart))
                                    .andReturn()
                                    .getResponse()
                                    .getContentAsString();
                    awaitCondition(
                            () -> hub.activeSubscriberCount() == 0,
                            2_000L,
                            "waiting subscriber should close");
                    assertTrue(
                            waitBody.contains("run_waiting_for_user_action"),
                            "expected run_waiting_for_user_action snapshot");
                });
    }

    @Test
    void wakesAndUnregistersImmediatelyWhenEmitterCompletes() throws Exception {
        withIsolatedSchema(
                "athena_run_stream_wake",
                (jdbc, tx, sqlSession) -> {
                    seedGraphRun(
                            jdbc,
                            "u_rs",
                            "s_rs",
                            "t_rs",
                            "gv_rs",
                            "br_rs",
                            "r_run",
                            GraphRunStatus.RUNNING);

                    RunStreamNotificationHub hub = new RunStreamNotificationHub();
                    RunStreamProperties props = new RunStreamProperties(5_000L, 100, 15_000L, 0L);
                    RunStreamService service = buildService(sqlSession, hub, props);

                    AtomicReference<SseEmitter> emitterRef = new AtomicReference<>();
                    MockMvc mockMvc =
                            buildMockMvc(
                                    () -> {
                                        SseEmitter emitter =
                                                service.streamRun(
                                                        "s_rs", "u_rs", "r_run", null, null, false);
                                        emitterRef.set(emitter);
                                        return emitter;
                                    },
                                    false);
                    MvcResult start =
                            mockMvc.perform(get("/sse")).andExpect(request().asyncStarted()).andReturn();
                    assertEquals(0L, emitterRef.get().getTimeout());

                    awaitCondition(
                            () -> hub.activeSubscriberCount() == 1,
                            2_000L,
                            "subscriber should register");
                    long closeStartedNs = System.nanoTime();
                    dispatchAsyncComplete(start);
                    awaitCondition(
                            () -> hub.activeSubscriberCount() == 0,
                            1_500L,
                            "subscriber should unregister promptly");
                    long elapsedMs = (System.nanoTime() - closeStartedNs) / 1_000_000L;
                    assertTrue(
                            elapsedMs < 1_500L,
                            "expected wake before readBlockMs, actual=" + elapsedMs + "ms");
                });
    }

    @Test
    void enforcesConfiguredMaxConnectionDurationAndEmitsKeepaliveHeartbeat() throws Exception {
        withIsolatedSchema(
                "athena_run_stream_hb",
                (jdbc, tx, sqlSession) -> {
                    seedGraphRun(
                            jdbc,
                            "u_rs",
                            "s_rs",
                            "t_rs",
                            "gv_rs",
                            "br_rs",
                            "r_hb",
                            GraphRunStatus.RUNNING);

                    RunStreamNotificationHub hub = new RunStreamNotificationHub();
                    RunStreamProperties props = new RunStreamProperties(2_000L, 100, 1_000L, 2_500L);
                    RunStreamService service = buildService(sqlSession, hub, props);

                    AtomicReference<SseEmitter> emitterRef = new AtomicReference<>();
                    MockMvc mockMvc =
                            buildMockMvc(
                                    () -> {
                                        SseEmitter emitter =
                                                service.streamRun(
                                                        "s_rs", "u_rs", "r_hb", null, null, false);
                                        emitterRef.set(emitter);
                                        return emitter;
                                    },
                                    false);
                    MvcResult start =
                            mockMvc.perform(get("/sse")).andExpect(request().asyncStarted()).andReturn();
                    assertEquals(2_500L, emitterRef.get().getTimeout());
                    start.getAsyncResult(5_000L);

                    String body =
                            mockMvc.perform(asyncDispatch(start))
                                    .andReturn()
                                    .getResponse()
                                    .getContentAsString();
                    awaitCondition(
                            () -> hub.activeSubscriberCount() == 0,
                            2_000L,
                            "subscriber should close on timeout");
                    assertTrue(body.contains(":keepalive"), "expected keepalive comment frame");
                });
    }

    @Test
    void cleansUpSubscriptionWhenKeepaliveSendFails() throws Exception {
        withIsolatedSchema(
                "athena_run_stream_fail",
                (jdbc, tx, sqlSession) -> {
                    seedGraphRun(
                            jdbc,
                            "u_rs",
                            "s_rs",
                            "t_rs",
                            "gv_rs",
                            "br_rs",
                            "r_fail",
                            GraphRunStatus.RUNNING);

                    RunStreamNotificationHub hub = new RunStreamNotificationHub();
                    RunStreamProperties props = new RunStreamProperties(2_000L, 100, 1_000L, 0L);
                    RunStreamService service = buildService(sqlSession, hub, props);

                    MockMvc mockMvc =
                            buildMockMvc(
                                    () ->
                                            service.streamRun(
                                                    "s_rs", "u_rs", "r_fail", null, null, false),
                                    true);
                    mockMvc.perform(get("/sse")).andExpect(request().asyncStarted()).andReturn();

                    awaitCondition(
                            () -> hub.activeSubscriberCount() == 0,
                            3_500L,
                            "subscriber should close after send IOException");
                });
    }

    private static void dispatchAsyncComplete(MvcResult mvcResult) throws IOException {
        org.springframework.mock.web.MockAsyncContext asyncContext =
                (org.springframework.mock.web.MockAsyncContext)
                        mvcResult.getRequest().getAsyncContext();
        jakarta.servlet.AsyncEvent event = new jakarta.servlet.AsyncEvent(asyncContext);
        for (jakarta.servlet.AsyncListener listener : asyncContext.getListeners()) {
            listener.onComplete(event);
        }
    }

    private static MockMvc buildMockMvc(Supplier<SseEmitter> emitterSupplier, boolean failOnWrite) {
        var builder = MockMvcBuilders.standaloneSetup(new TestSseController(emitterSupplier));
        if (failOnWrite) {
            builder.addFilters(new FailingOutputStreamFilter());
        }
        return builder.build();
    }

    @RestController
    private static final class TestSseController {
        private final Supplier<SseEmitter> emitterSupplier;

        private TestSseController(Supplier<SseEmitter> emitterSupplier) {
            this.emitterSupplier = emitterSupplier;
        }

        @GetMapping("/sse")
        SseEmitter stream() {
            return emitterSupplier.get();
        }
    }

    private static final class FailingOutputStreamFilter extends OncePerRequestFilter {
        @Override
        protected void doFilterInternal(
                HttpServletRequest request,
                HttpServletResponse response,
                FilterChain filterChain)
                throws ServletException, IOException {
            HttpServletResponseWrapper wrapper =
                    new HttpServletResponseWrapper(response) {
                        @Override
                        public ServletOutputStream getOutputStream() {
                            return new ServletOutputStream() {
                                private final AtomicBoolean ready = new AtomicBoolean(true);

                                @Override
                                public boolean isReady() {
                                    return ready.get();
                                }

                                @Override
                                public void setWriteListener(WriteListener writeListener) {
                                    // 测试流无需异步写监听
                                }

                                @Override
                                public void write(int b) throws IOException {
                                    throw new IOException("simulated broken pipe");
                                }

                                @Override
                                public void write(byte[] b, int off, int len) throws IOException {
                                    throw new IOException("simulated broken pipe");
                                }
                            };
                        }
                    };
            filterChain.doFilter(request, wrapper);
        }
    }

    private static RunStreamService buildService(
            SqlSessionTemplate sqlSession,
            RunStreamNotificationHub hub,
            RunStreamProperties props) {
        return new RunStreamService(
                new SessionAccessService(sqlSession.getMapper(SessionMapper.class)),
                sqlSession.getMapper(GraphRunMapper.class),
                sqlSession.getMapper(InterruptTicketMapper.class),
                null,
                hub,
                JacksonConfig.sharedJsonMapper(),
                props);
    }

    private static void awaitCondition(BooleanSupplier condition, long timeoutMs, String message)
            throws InterruptedException {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            if (condition.getAsBoolean()) {
                return;
            }
            Thread.sleep(20L);
        }
        assertTrue(condition.getAsBoolean(), message);
    }

    private static void seedGraphRun(
            JdbcTemplate jdbc,
            String userId,
            String sessionId,
            String threadId,
            String graphVersionId,
            String branchId,
            String runId,
            GraphRunStatus status) {
        Timestamp now = Timestamp.from(Instant.now());
        jdbc.update(
                "INSERT INTO users (id, status, auth_provider, created_at, updated_at)"
                        + " VALUES (?, 'active', 'mock', ?, ?)",
                userId, now, now);
        jdbc.update(
                "INSERT INTO sessions (id, owner_id, title, origin, created_at, updated_at)"
                        + " VALUES (?, ?, 'Stream Test', 'user', ?, ?)",
                sessionId, userId, now, now);
        jdbc.update(
                "INSERT INTO graph_definitions (id, slug, name, kind, created_at, updated_at)"
                        + " VALUES ('gd_rs', 'stream_test', 'Stream Test', 'CODE', ?, ?)",
                now, now);
        jdbc.update(
                "INSERT INTO graph_versions (id, graph_id, version_no, spec, ir_sha256, status,"
                        + " published_at, created_at, updated_at)"
                        + " VALUES (?, 'gd_rs', 1, '{}'::jsonb, ?, 'PUBLISHED', ?, ?, ?)",
                graphVersionId, "0".repeat(64), now, now, now);
        jdbc.update(
                "INSERT INTO threads (id, session_id, owner_id, default_graph_version_id,"
                        + " created_at, updated_at)"
                        + " VALUES (?, ?, ?, ?, ?, ?)",
                threadId, sessionId, userId, graphVersionId, now, now);
        jdbc.update(
                "INSERT INTO thread_branches (id, thread_id, name, graph_version_id, status,"
                        + " created_at, updated_at)"
                        + " VALUES (?, ?, 'main', ?, 'ACTIVE', ?, ?)",
                branchId, threadId, graphVersionId, now, now);
        seedGraphRunRowOnly(
                jdbc, userId, sessionId, threadId, graphVersionId, branchId, runId, status);
    }

    private static void seedGraphRunRowOnly(
            JdbcTemplate jdbc,
            String userId,
            String sessionId,
            String threadId,
            String graphVersionId,
            String branchId,
            String runId,
            GraphRunStatus status) {
        Timestamp now = Timestamp.from(Instant.now());
        jdbc.update(
                "INSERT INTO graph_runs (id, thread_id, branch_id, graph_version_id, trigger_type,"
                        + " status, execution_epoch, session_id, owner_id, created_at, updated_at)"
                        + " VALUES (?, ?, ?, ?, 'USER_MESSAGE', ?, 1, ?, ?, ?, ?)",
                runId,
                threadId,
                branchId,
                graphVersionId,
                status.name(),
                sessionId,
                userId,
                now,
                now);
    }

    private static void withIsolatedSchema(
            String prefix,
            ThrowingTriConsumer<JdbcTemplate, TransactionTemplate, SqlSessionTemplate> action)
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
            TransactionTemplate tx = new TransactionTemplate(new DataSourceTransactionManager(ds));
            action.accept(new JdbcTemplate(ds), tx, createSqlSession(ds));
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

        configuration.addMapper(SessionMapper.class);
        configuration.addMapper(GraphRunMapper.class);
        configuration.addMapper(InterruptTicketMapper.class);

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
