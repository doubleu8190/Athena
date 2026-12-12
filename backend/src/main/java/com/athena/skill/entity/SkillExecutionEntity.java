package com.athena.skill.entity;

import com.athena.config.typehandler.StringListJsonbTypeHandler;
import com.athena.sandbox.SandboxModels.SavedArtifactInfo;
import com.athena.skill.entity.SkillExecutionEntity;
import com.athena.skill.enums.SkillExecutionStatus;
import com.athena.skill.model.SkillModels.SkillDependencyCheckResponse;
import com.athena.skill.typehandler.SavedArtifactListTypeHandler;
import com.athena.skill.typehandler.SkillDependencyCheckTypeHandler;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import java.time.Instant;
import java.util.List;

/**
 * 技能脚本执行记录实体（对应 skill_executions 表）。
 */
@TableName(value = "skill_executions", autoResultMap = true)
public class SkillExecutionEntity {

    @TableId
    private String id;

    private String runId;
    private String sessionId;
    private String toolCallRecordId;
    private String skillId;
    private String skillVersionId;
    private String scriptPath;

    @TableField(typeHandler = StringListJsonbTypeHandler.class)
    private List<String> inputFileIds;

    private String parametersSha256;
    private String pythonVersion;

    @TableField(typeHandler = SkillDependencyCheckTypeHandler.class)
    private SkillDependencyCheckResponse dependencyCheck;

    private SkillExecutionStatus status;
    private String logObjectKey;
    private Boolean logTruncated;
    private String logErrorCode;
    private String errorCode;
    private String cleanupErrorCode;

    @TableField(typeHandler = SavedArtifactListTypeHandler.class)
    private List<SavedArtifactInfo> resultArtifacts;

    private Instant createdAt;
    private Instant finishedAt;

    public String getId() {
        return id;
    }

    public void setId(String id) {
        this.id = id;
    }

    public String getRunId() {
        return runId;
    }

    public void setRunId(String runId) {
        this.runId = runId;
    }

    public String getSessionId() {
        return sessionId;
    }

    public void setSessionId(String sessionId) {
        this.sessionId = sessionId;
    }

    public String getToolCallRecordId() {
        return toolCallRecordId;
    }

    public void setToolCallRecordId(String toolCallRecordId) {
        this.toolCallRecordId = toolCallRecordId;
    }

    public String getSkillId() {
        return skillId;
    }

    public void setSkillId(String skillId) {
        this.skillId = skillId;
    }

    public String getSkillVersionId() {
        return skillVersionId;
    }

    public void setSkillVersionId(String skillVersionId) {
        this.skillVersionId = skillVersionId;
    }

    public String getScriptPath() {
        return scriptPath;
    }

    public void setScriptPath(String scriptPath) {
        this.scriptPath = scriptPath;
    }

    public List<String> getInputFileIds() {
        return inputFileIds;
    }

    public void setInputFileIds(List<String> inputFileIds) {
        this.inputFileIds = inputFileIds;
    }

    public String getParametersSha256() {
        return parametersSha256;
    }

    public void setParametersSha256(String parametersSha256) {
        this.parametersSha256 = parametersSha256;
    }

    public String getPythonVersion() {
        return pythonVersion;
    }

    public void setPythonVersion(String pythonVersion) {
        this.pythonVersion = pythonVersion;
    }

    public SkillDependencyCheckResponse getDependencyCheck() {
        return dependencyCheck;
    }

    public void setDependencyCheck(SkillDependencyCheckResponse dependencyCheck) {
        this.dependencyCheck = dependencyCheck;
    }

    public SkillExecutionStatus getStatus() {
        return status;
    }

    public void setStatus(SkillExecutionStatus status) {
        this.status = status;
    }

    public String getLogObjectKey() {
        return logObjectKey;
    }

    public void setLogObjectKey(String logObjectKey) {
        this.logObjectKey = logObjectKey;
    }

    public Boolean getLogTruncated() {
        return logTruncated;
    }

    public void setLogTruncated(Boolean logTruncated) {
        this.logTruncated = logTruncated;
    }

    public String getLogErrorCode() {
        return logErrorCode;
    }

    public void setLogErrorCode(String logErrorCode) {
        this.logErrorCode = logErrorCode;
    }

    public String getErrorCode() {
        return errorCode;
    }

    public void setErrorCode(String errorCode) {
        this.errorCode = errorCode;
    }

    public String getCleanupErrorCode() {
        return cleanupErrorCode;
    }

    public void setCleanupErrorCode(String cleanupErrorCode) {
        this.cleanupErrorCode = cleanupErrorCode;
    }

    public List<SavedArtifactInfo> getResultArtifacts() {
        return resultArtifacts;
    }

    public void setResultArtifacts(List<SavedArtifactInfo> resultArtifacts) {
        this.resultArtifacts = resultArtifacts;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }

    public void setCreatedAt(Instant createdAt) {
        this.createdAt = createdAt;
    }

    public Instant getFinishedAt() {
        return finishedAt;
    }

    public void setFinishedAt(Instant finishedAt) {
        this.finishedAt = finishedAt;
    }
}
