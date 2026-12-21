package com.athena.run.service;

import static org.assertj.core.api.Assertions.assertThat;

import com.athena.llm.enums.LlmProtocol;
import com.athena.llm.enums.TokenizerEncoding;
import com.athena.llm.model.LlmModels.ModelSnapshot;
import com.athena.run.RunIntegrationTestSupport;
import com.athena.run.entity.RunEntity;
import com.athena.run.enums.RunStatus;
import com.athena.run.model.RunSnapshotModels.RunSkillSnapshot;
import com.athena.run.model.RunSnapshotModels.RunToolSnapshot;
import com.athena.security.enums.UserRole;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;

class RunSnapshotServiceTest {

    @Test
    void saveAndHydrate_copiesAllSixSnapshotFields() throws Exception {
        RunIntegrationTestSupport.withIsolatedPg(
                "run_snap",
                ctx -> {
                    Instant now = ctx.clock().instant();
                    RunIntegrationTestSupport.seedUser(ctx.jdbc(), "usr_1", UserRole.MEMBER, now);
                    RunIntegrationTestSupport.seedSession(ctx.jdbc(), "ses_1", "usr_1", null, now);
                    RunIntegrationTestSupport.seedRun(
                            ctx.transactionTemplate(),
                            ctx.jdbc(),
                            "run_1",
                            "ses_1",
                            "usr_1",
                            RunStatus.QUEUED,
                            now);

                    ModelSnapshot modelSnapshot =
                            new ModelSnapshot(
                                    "prof_1",
                                    "prov_1",
                                    "openai_compatible",
                                    LlmProtocol.CHAT_COMPLETIONS,
                                    "GPT-4o",
                                    "gpt-4o",
                                    null,
                                    false,
                                    1,
                                    128000,
                                    TokenizerEncoding.O200K_BASE,
                                    true,
                                    true,
                                    true,
                                    4096,
                                    30,
                                    300,
                                    4,
                                    0.7);
                    RunSkillSnapshot skillSnapshot =
                            new RunSkillSnapshot(1, List.of("sk_1"), List.of());
                    RunToolSnapshot toolSnapshot =
                            new RunToolSnapshot(List.of("tool_1"), 1, "summary");

                    RunEntity source = new RunEntity();
                    source.setId("run_1");
                    source.setModelSnapshot(modelSnapshot);
                    source.setSkillSnapshot(skillSnapshot);
                    source.setToolSnapshot(toolSnapshot);
                    source.setInputFileIds(List.of("file_1"));
                    source.setKnowledgeBaseIds(List.of("kb_1"));
                    source.setSubagentSystemPrompt("You are a helper.");

                    ctx.snapshotService().saveSnapshot(source);

                    RunEntity target = new RunEntity();
                    target.setId("run_1");
                    ctx.snapshotService().hydrate(target);

                    assertThat(target.getModelSnapshot()).isEqualTo(modelSnapshot);
                    assertThat(target.getSkillSnapshot()).isEqualTo(skillSnapshot);
                    assertThat(target.getToolSnapshot()).isEqualTo(toolSnapshot);
                    assertThat(target.getInputFileIds()).containsExactly("file_1");
                    assertThat(target.getKnowledgeBaseIds()).containsExactly("kb_1");
                    assertThat(target.getSubagentSystemPrompt()).isEqualTo("You are a helper.");

                    RunEntity batchTarget = new RunEntity();
                    batchTarget.setId("run_1");
                    ctx.snapshotService().hydrateAll(List.of(batchTarget));
                    assertThat(batchTarget.getModelSnapshot()).isEqualTo(modelSnapshot);
                    assertThat(batchTarget.getSubagentSystemPrompt())
                            .isEqualTo("You are a helper.");
                });
    }
}
