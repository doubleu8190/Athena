package com.athena.run.entity;

import com.athena.config.typehandler.StringListJsonbTypeHandler;
import com.athena.llm.model.LlmModels.ModelSnapshot;
import com.athena.run.model.RunSnapshotModels.RunSkillSnapshot;
import com.athena.run.model.RunSnapshotModels.RunToolSnapshot;
import com.athena.run.typehandler.ModelSnapshotTypeHandler;
import com.athena.run.typehandler.RunSkillSnapshotTypeHandler;
import com.athena.run.typehandler.RunToolSnapshotTypeHandler;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import java.util.List;

/**
 * Run 不可变配置快照实体（对应 run_snapshots 表，与主表 runs 垂直拆分以降低高频更新行宽）。
 */
@TableName(value = "run_snapshots", autoResultMap = true)
public class RunSnapshotEntity {

    @TableId
    private String runId;

    @TableField(value = "model_snapshot_json", typeHandler = ModelSnapshotTypeHandler.class)
    private ModelSnapshot modelSnapshot;

    @TableField(typeHandler = RunSkillSnapshotTypeHandler.class)
    private RunSkillSnapshot skillSnapshot;

    @TableField(typeHandler = RunToolSnapshotTypeHandler.class)
    private RunToolSnapshot toolSnapshot;

    @TableField(typeHandler = StringListJsonbTypeHandler.class)
    private List<String> inputFileIds;

    @TableField(typeHandler = StringListJsonbTypeHandler.class)
    private List<String> knowledgeBaseIds;

    private String subagentSystemPrompt;

    public String getRunId() {
        return runId;
    }

    public void setRunId(String runId) {
        this.runId = runId;
    }

    public ModelSnapshot getModelSnapshot() {
        return modelSnapshot;
    }

    public void setModelSnapshot(ModelSnapshot modelSnapshot) {
        this.modelSnapshot = modelSnapshot;
    }

    public RunSkillSnapshot getSkillSnapshot() {
        return skillSnapshot;
    }

    public void setSkillSnapshot(RunSkillSnapshot skillSnapshot) {
        this.skillSnapshot = skillSnapshot;
    }

    public RunToolSnapshot getToolSnapshot() {
        return toolSnapshot;
    }

    public void setToolSnapshot(RunToolSnapshot toolSnapshot) {
        this.toolSnapshot = toolSnapshot;
    }

    public List<String> getInputFileIds() {
        return inputFileIds;
    }

    public void setInputFileIds(List<String> inputFileIds) {
        this.inputFileIds = inputFileIds;
    }

    public List<String> getKnowledgeBaseIds() {
        return knowledgeBaseIds;
    }

    public void setKnowledgeBaseIds(List<String> knowledgeBaseIds) {
        this.knowledgeBaseIds = knowledgeBaseIds;
    }

    public String getSubagentSystemPrompt() {
        return subagentSystemPrompt;
    }

    public void setSubagentSystemPrompt(String subagentSystemPrompt) {
        this.subagentSystemPrompt = subagentSystemPrompt;
    }

    public static RunSnapshotEntity fromRun(RunEntity run) {
        RunSnapshotEntity snapshot = new RunSnapshotEntity();
        snapshot.setRunId(run.getId());
        snapshot.setModelSnapshot(run.getModelSnapshot());
        snapshot.setSkillSnapshot(run.getSkillSnapshot());
        snapshot.setToolSnapshot(run.getToolSnapshot());
        snapshot.setInputFileIds(run.getInputFileIds() != null ? run.getInputFileIds() : List.of());
        snapshot.setKnowledgeBaseIds(run.getKnowledgeBaseIds());
        snapshot.setSubagentSystemPrompt(run.getSubagentSystemPrompt());
        return snapshot;
    }
}
