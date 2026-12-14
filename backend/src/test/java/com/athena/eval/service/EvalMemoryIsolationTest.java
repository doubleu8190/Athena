package com.athena.eval.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

import com.athena.eval.EvalIntegrationTestSupport;
import com.athena.memory.enums.SaveMemoryStatus;
import com.athena.memory.model.MemoryModels.SaveMemoryOutcome;
import com.athena.memory.model.MemoryModels.SearchMemoriesOutcome;
import com.athena.preference.entity.UserMemoryEntity;
import com.athena.preference.enums.UserMemorySource;
import com.athena.security.model.AuthContext;
import org.junit.jupiter.api.Test;

class EvalMemoryIsolationTest {

    @Test
    void evalSaveSetsEvalTrialIdAndSkipsQdrantIndexing() throws Exception {
        EvalIntegrationTestSupport.withIsolatedPg(
                "eval_mem_save",
                ctx -> {
                    AuthContext admin =
                            EvalIntegrationTestSupport.seedAdmin(
                                    ctx.jdbc(), "usr_mem_1", EvalIntegrationTestSupport.DEFAULT_NOW);
                    String userId = admin.user().id();

                    SaveMemoryOutcome outcome =
                            ctx.memoryService()
                                    .saveMemory(
                                            userId,
                                            "评测初始记忆：用户偏好中文回复",
                                            "personal",
                                            null,
                                            "preference",
                                            true,
                                            UserMemorySource.MANUAL,
                                            "sess_eval_1",
                                            "etrial_123");

                    assertEquals(SaveMemoryStatus.CREATED, outcome.status());
                    UserMemoryEntity saved =
                            ctx.userMemoryMapper().selectById(outcome.memory().id());
                    assertNotNull(saved);
                    assertEquals("etrial_123", saved.getEvalTrialId());
                    assertEquals(0, ctx.qdrantSentinel().requestCount());
                });
    }

    @Test
    void evalSearchSkipsQdrantAndUsesPostgresTrialScope() throws Exception {
        EvalIntegrationTestSupport.withIsolatedPg(
                "eval_mem_search",
                ctx -> {
                    AuthContext admin =
                            EvalIntegrationTestSupport.seedAdmin(
                                    ctx.jdbc(), "usr_mem_2", EvalIntegrationTestSupport.DEFAULT_NOW);
                    String userId = admin.user().id();

                    ctx.memoryService()
                            .saveMemory(
                                    userId,
                                    "评测专属记忆：北京总部电话 010-1234",
                                    "personal",
                                    null,
                                    "fact",
                                    false,
                                    UserMemorySource.MANUAL,
                                    "sess_eval_1",
                                    "etrial_123");
                    ctx.memoryService()
                            .saveMemory(
                                    userId,
                                    "其他评测记忆：北京分部电话 010-9999",
                                    "personal",
                                    null,
                                    "fact",
                                    false,
                                    UserMemorySource.MANUAL,
                                    "sess_eval_2",
                                    "etrial_other");

                    SearchMemoriesOutcome result =
                            ctx.memoryService()
                                    .searchMemories(
                                            userId,
                                            null,
                                            "北京",
                                            "all",
                                            null,
                                            null,
                                            10,
                                            1000L,
                                            false,
                                            "etrial_123");

                    assertEquals(1, result.items().size());
                    assertEquals("评测专属记忆：北京总部电话 010-1234", result.items().getFirst().content());
                    assertEquals(0, ctx.qdrantSentinel().requestCount());
                });
    }
}
