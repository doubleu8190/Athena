package com.athena.run.service;


import com.athena.llm.enums.TokenizerEncoding;
import static org.assertj.core.api.Assertions.assertThat;

import com.athena.llm.model.LlmModels.ModelSnapshot;
import com.athena.run.entity.RunEntity;
import com.athena.run.entity.RunSnapshotEntity;
import com.athena.run.mapper.RunSnapshotMapper;
import com.athena.run.model.RunSnapshotModels.RunSkillSnapshot;
import com.athena.run.model.RunSnapshotModels.RunToolSnapshot;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

class RunSnapshotServiceTest {

    @Test
    void saveAndHydrate_copiesAllSixSnapshotFields() {
        List<RunSnapshotEntity> inserted = new ArrayList<>();
        RunSnapshotMapper mapper =
                (RunSnapshotMapper)
                        Proxy.newProxyInstance(
                                RunSnapshotMapper.class.getClassLoader(),
                                new Class<?>[] {RunSnapshotMapper.class},
                                (proxy, method, args) -> {
                                    if ("insert".equals(method.getName())) {
                                        inserted.add((RunSnapshotEntity) args[0]);
                                        return 1;
                                    }
                                    if ("selectById".equals(method.getName())) {
                                        String id = (String) args[0];
                                        return inserted.stream()
                                                .filter(s -> id.equals(s.getRunId()))
                                                .findFirst()
                                                .orElse(null);
                                    }
                                    if ("selectList".equals(method.getName())) {
                                        return List.copyOf(inserted);
                                    }
                                    return null;
                                });

        RunSnapshotService service = new RunSnapshotService(mapper);

        ModelSnapshot modelSnapshot =
                new ModelSnapshot(
                        "prof_1",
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
        RunSkillSnapshot skillSnapshot = new RunSkillSnapshot(1, List.of("sk_1"), List.of());
        RunToolSnapshot toolSnapshot = new RunToolSnapshot(List.of("tool_1"), 1, "summary");

        RunEntity source = new RunEntity();
        source.setId("run_1");
        source.setModelSnapshot(modelSnapshot);
        source.setSkillSnapshot(skillSnapshot);
        source.setToolSnapshot(toolSnapshot);
        source.setInputFileIds(List.of("file_1"));
        source.setKnowledgeBaseIds(List.of("kb_1"));
        source.setSubagentSystemPrompt("You are a helper.");

        service.saveSnapshot(source);
        assertThat(inserted).hasSize(1);

        RunEntity target = new RunEntity();
        target.setId("run_1");
        service.hydrate(target);

        assertThat(target.getModelSnapshot()).isEqualTo(modelSnapshot);
        assertThat(target.getSkillSnapshot()).isEqualTo(skillSnapshot);
        assertThat(target.getToolSnapshot()).isEqualTo(toolSnapshot);
        assertThat(target.getInputFileIds()).containsExactly("file_1");
        assertThat(target.getKnowledgeBaseIds()).containsExactly("kb_1");
        assertThat(target.getSubagentSystemPrompt()).isEqualTo("You are a helper.");

        RunEntity batchTarget = new RunEntity();
        batchTarget.setId("run_1");
        service.hydrateAll(List.of(batchTarget));
        assertThat(batchTarget.getModelSnapshot()).isEqualTo(modelSnapshot);
        assertThat(batchTarget.getSubagentSystemPrompt()).isEqualTo("You are a helper.");
    }
}
