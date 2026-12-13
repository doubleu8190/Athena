package com.athena.run.worker;

import com.athena.run.entity.RunEntity;
import com.athena.run.mapper.RunMapper;
import com.athena.run.service.RunSnapshotService;
import com.athena.tool.runtime.ToolRunResolver;
import com.athena.tool.runtime.ToolRunView;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import org.springframework.stereotype.Component;

/**
 * 将 run 模块的 RunEntity 与快照水合逻辑适配为 tool 模块消费的 ToolRunView 只读视图。
 */
@Component
public class RunEntityToolRunResolver implements ToolRunResolver {

    private final RunMapper runMapper;
    private final RunSnapshotService runSnapshotService;

    public RunEntityToolRunResolver(
            RunMapper runMapper, RunSnapshotService runSnapshotService) {
        this.runMapper = runMapper;
        this.runSnapshotService = runSnapshotService;
    }

    @Override
    public Optional<ToolRunView> resolveByRunId(String runId) {
        if (runId == null || runId.isBlank()) {
            return Optional.empty();
        }
        RunEntity currentRun = runMapper.selectById(runId);
        if (currentRun == null) {
            return Optional.empty();
        }
        if (currentRun.getModelSnapshot() == null) {
            runSnapshotService.hydrate(currentRun);
        }
        return Optional.of(from(currentRun));
    }

    public static ToolRunView from(RunEntity run) {
        if (run == null) {
            return null;
        }
        Set<String> allowedToolIds = run.getToolSnapshot() != null && run.getToolSnapshot().allowedToolIds() != null
                ? new LinkedHashSet<>(run.getToolSnapshot().allowedToolIds())
                : Set.of();
        Set<String> selectedSkillIds = run.getSkillSnapshot() != null
                && run.getSkillSnapshot().selectedSkillIds() != null
                        ? new LinkedHashSet<>(run.getSkillSnapshot().selectedSkillIds())
                        : Set.of();
        List<String> inputFileIds = run.getInputFileIds() != null ? List.copyOf(run.getInputFileIds()) : List.of();
        List<String> knowledgeBaseIds = run.getKnowledgeBaseIds() != null ? List.copyOf(run.getKnowledgeBaseIds())
                : null;
        return new ToolRunView(
                run.getOwnerId(),
                run.getSessionId(),
                run.getDepth(),
                allowedToolIds,
                selectedSkillIds,
                inputFileIds,
                knowledgeBaseIds,
                run.getEvalTrialId());
    }
}
