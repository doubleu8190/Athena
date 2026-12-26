package com.athena.memory.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.athena.config.TestProperties;
import com.athena.config.properties.EmbeddingProperties;
import com.athena.config.properties.QdrantProperties;
import com.athena.knowledge.client.RemoteEmbeddingClient;
import com.athena.knowledge.pipeline.ChineseTokenizer;
import com.athena.memory.client.MemoryQdrantClient;
import com.athena.memory.model.MemoryModels;
import com.athena.memory.service.MemoryIndexService;
import com.athena.memory.service.MemoryService;
import com.athena.org.mapper.UserMapper;
import com.athena.preference.PreferencePostgresTestSupport;
import com.athena.preference.mapper.UserMemoryMapper;
import com.athena.preference.mapper.UserWorkProfileMapper;
import com.athena.project.mapper.ProjectMapper;
import com.athena.security.filter.AuthPrecheckFilter;
import com.athena.security.model.AuthContext;
import com.athena.web.GlobalExceptionHandler;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.fasterxml.jackson.databind.SerializationFeature;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import javax.sql.DataSource;
import okhttp3.OkHttpClient;
import org.junit.jupiter.api.Test;
import org.springframework.aop.support.AopUtils;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.EnableTransactionManagement;

class UserMemoryControllerTest {

    private static final Instant NOW = Instant.parse("2026-12-05T10:00:00Z");

    @Configuration
    @EnableTransactionManagement(proxyTargetClass = true)
    static class MemoryTxConfig {

        @Bean
        PlatformTransactionManager transactionManager(DataSource dataSource) {
            return new DataSourceTransactionManager(dataSource);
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

    @Test
    void memoriesCrudAndQuotaLimitError() throws Exception {
        PreferencePostgresTestSupport.withIsolatedSchema(
                "memory_ctrl",
                NOW,
                pg -> {
                    AuthContext ctx =
                            PreferencePostgresTestSupport.seedMember(pg, "usr_m1", NOW);
                    QdrantProperties qdrantProps = TestProperties.qdrant().timeoutSeconds(1).build();
                    EmbeddingProperties embeddingProps = EmbeddingProperties.defaults();
                    OkHttpClient http =
                            new OkHttpClient.Builder()
                                    .connectTimeout(Duration.ofMillis(200))
                                    .readTimeout(Duration.ofMillis(200))
                                    .writeTimeout(Duration.ofMillis(200))
                                    .build();
                    MemoryIndexService indexService =
                            new MemoryIndexService(
                                    new MemoryQdrantClient(qdrantProps, embeddingProps, http),
                                    new RemoteEmbeddingClient(embeddingProps, http),
                                    new ChineseTokenizer());
                    try (AnnotationConfigApplicationContext appCtx =
                            new AnnotationConfigApplicationContext()) {
                        appCtx.registerBean(DataSource.class, pg::dataSource);
                        appCtx.registerBean(UserMemoryMapper.class, pg::memoryMapper);
                        appCtx.registerBean(UserWorkProfileMapper.class, pg::profileMapper);
                        appCtx.registerBean(UserMapper.class, pg::userMapper);
                        appCtx.registerBean(ProjectMapper.class, pg::projectMapper);
                        appCtx.registerBean(MemoryIndexService.class, () -> indexService);
                        appCtx.registerBean(Clock.class, () -> Clock.fixed(NOW, ZoneOffset.UTC));
                        appCtx.register(MemoryTxConfig.class);
                        appCtx.refresh();

                        MemoryService memoryService = appCtx.getBean(MemoryService.class);
                        assertThat(AopUtils.isAopProxy(memoryService)).isTrue();

                        ObjectMapper mapper = new ObjectMapper();
                        mapper.findAndRegisterModules();
                        mapper.setPropertyNamingStrategy(PropertyNamingStrategies.SNAKE_CASE);
                        mapper.disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);

                        UserMemoryController controller = new UserMemoryController(memoryService);
                        MockMvc mvc =
                                MockMvcBuilders.standaloneSetup(controller)
                                        .setControllerAdvice(new GlobalExceptionHandler())
                                        .setMessageConverters(
                                                new MappingJackson2HttpMessageConverter(mapper))
                                        .build();

                        MvcResult createResult =
                                mvc.perform(
                                                post("/api/v1/me/memories")
                                                        .requestAttr(
                                                                AuthPrecheckFilter
                                                                        .PRE_AUTH_CONTEXT_ATTR,
                                                                ctx)
                                                        .contentType(MediaType.APPLICATION_JSON)
                                                        .content("{\"content\":\"偏好简洁要点式输出\"}"))
                                        .andExpect(status().isCreated())
                                        .andExpect(jsonPath("$.source").value("manual"))
                                        .andReturn();
                        String createdId =
                                mapper.readTree(createResult.getResponse().getContentAsString())
                                        .get("id")
                                        .asText();
                        assertThat(createResult.getResponse().getHeader(HttpHeaders.LOCATION))
                                .isEqualTo("/api/v1/me/memories/" + createdId);

                        mvc.perform(
                                        get("/api/v1/me/memories")
                                                .requestAttr(
                                                        AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR,
                                                        ctx))
                                .andExpect(status().isOk())
                                .andExpect(jsonPath("$.total").value(1))
                                .andExpect(
                                        jsonPath("$.limit")
                                                .value(MemoryModels.MAX_MEMORIES_PER_USER))
                                .andExpect(jsonPath("$.items[0].id").value(createdId));

                        mvc.perform(
                                        patch("/api/v1/me/memories/" + createdId)
                                                .requestAttr(
                                                        AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR,
                                                        ctx)
                                                .contentType(MediaType.APPLICATION_JSON)
                                                .content("{\"content\":\"更新后的记忆\"}"))
                                .andExpect(status().isOk())
                                .andExpect(jsonPath("$.content").value("更新后的记忆"));

                        mvc.perform(
                                        delete("/api/v1/me/memories/" + createdId)
                                                .requestAttr(
                                                        AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR,
                                                        ctx))
                                .andExpect(status().isNoContent());

                        mvc.perform(
                                        delete("/api/v1/me/memories/umem_missing")
                                                .requestAttr(
                                                        AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR,
                                                        ctx))
                                .andExpect(status().isNotFound())
                                .andExpect(jsonPath("$.detail").value("user_memory_not_found"));

                        List<Object[]> batchArgs =
                                new ArrayList<>(MemoryModels.MAX_MEMORIES_PER_USER);
                        for (int i = 0; i < MemoryModels.MAX_MEMORIES_PER_USER; i++) {
                            batchArgs.add(
                                    new Object[] {
                                        "umem_fill_" + i,
                                        "usr_m1",
                                        "fill content " + i,
                                        Timestamp.from(NOW),
                                        Timestamp.from(NOW)
                                    });
                        }
                        pg.jdbc()
                                .batchUpdate(
                                        "INSERT INTO user_memories (id, user_id, scope, category,"
                                                + " pinned, content, source, created_at,"
                                                + " updated_at) "
                                                + "VALUES (?, ?, 'personal', 'fact', false, ?,"
                                                + " 'manual', ?, ?)",
                                        batchArgs);

                        mvc.perform(
                                        post("/api/v1/me/memories")
                                                .requestAttr(
                                                        AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR,
                                                        ctx)
                                                .contentType(MediaType.APPLICATION_JSON)
                                                .content("{\"content\":\"超出上限的记忆\"}"))
                                .andExpect(status().isConflict())
                                .andExpect(jsonPath("$.detail").value("user_memory_limit_reached"));
                    } finally {
                        indexService.shutdown();
                        http.dispatcher().executorService().shutdown();
                        http.connectionPool().evictAll();
                    }
                });
    }
}
