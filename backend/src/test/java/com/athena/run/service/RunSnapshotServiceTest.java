package com.athena.run.service;

import static org.assertj.core.api.Assertions.assertThat;

import com.athena.run.entity.RunEntity;
import com.athena.run.entity.RunSnapshotEntity;
import com.athena.run.mapper.RunSnapshotMapper;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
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

        RunEntity source = new RunEntity();
        source.setId("run_1");
        source.setModelSnapshotJson(Map.of("model", "gpt-4o"));
        source.setSkillSnapshot(Map.of("selected_skill_ids", List.of("sk_1")));
        source.setToolSnapshot(Map.of("task_index", 1));
        source.setInputFileIds(List.of("file_1"));
        source.setKnowledgeBaseIds(List.of("kb_1"));
        source.setSubagentSystemPrompt("You are a helper.");

        service.saveSnapshot(source);
        assertThat(inserted).hasSize(1);

        RunEntity target = new RunEntity();
        target.setId("run_1");
        service.hydrate(target);

        assertThat(target.getModelSnapshotJson()).containsEntry("model", "gpt-4o");
        assertThat(target.getSkillSnapshot()).containsKey("selected_skill_ids");
        assertThat(target.getToolSnapshot()).containsEntry("task_index", 1);
        assertThat(target.getInputFileIds()).containsExactly("file_1");
        assertThat(target.getKnowledgeBaseIds()).containsExactly("kb_1");
        assertThat(target.getSubagentSystemPrompt()).isEqualTo("You are a helper.");

        RunEntity batchTarget = new RunEntity();
        batchTarget.setId("run_1");
        service.hydrateAll(List.of(batchTarget));
        assertThat(batchTarget.getModelSnapshotJson()).containsEntry("model", "gpt-4o");
        assertThat(batchTarget.getSubagentSystemPrompt()).isEqualTo("You are a helper.");
    }
}
