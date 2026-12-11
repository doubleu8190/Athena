package com.athena.run.entity;

import com.athena.config.typehandler.JsonbMapTypeHandler;
import com.athena.config.typehandler.StringListJsonbTypeHandler;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import java.util.List;
import java.util.Map;

/**
 * Run 不可变配置快照实体（对应 run_snapshots 表，与主表 runs 垂直拆分以降低高频更新行宽）。
 */
@TableName(value = "run_snapshots", autoResultMap = true)
public class RunSnapshotEntity {

    @TableId
    private String runId;

    @TableField(typeHandler = JsonbMapTypeHandler.class)
    private Map<String, Object> modelSnapshotJson;

    @TableField(typeHandler = JsonbMapTypeHandler.class)
    private Map<String, Object> skillSnapshot;

    @TableField(typeHandler = JsonbMapTypeHandler.class)
    private Map<String, Object> toolSnapshot;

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

    public Map<String, Object> getModelSnapshotJson() {
        return modelSnapshotJson;
    }

    public void setModelSnapshotJson(Map<String, Object> modelSnapshotJson) {
        this.modelSnapshotJson = modelSnapshotJson;
    }

    public Map<String, Object> getSkillSnapshot() {
        return skillSnapshot;
    }

    public void setSkillSnapshot(Map<String, Object> skillSnapshot) {
        this.skillSnapshot = skillSnapshot;
    }

    public Map<String, Object> getToolSnapshot() {
        return toolSnapshot;
    }

    public void setToolSnapshot(Map<String, Object> toolSnapshot) {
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
        snapshot.setModelSnapshotJson(
                run.getModelSnapshotJson() != null ? run.getModelSnapshotJson() : Map.of());
        snapshot.setSkillSnapshot(run.getSkillSnapshot());
        snapshot.setToolSnapshot(run.getToolSnapshot());
        snapshot.setInputFileIds(run.getInputFileIds() != null ? run.getInputFileIds() : List.of());
        snapshot.setKnowledgeBaseIds(run.getKnowledgeBaseIds());
        snapshot.setSubagentSystemPrompt(run.getSubagentSystemPrompt());
        return snapshot;
    }
}
