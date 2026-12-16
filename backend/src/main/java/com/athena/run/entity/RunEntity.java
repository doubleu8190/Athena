package com.athena.run.entity;

import java.time.Instant;
import java.util.List;

import com.athena.llm.model.LlmModels.ModelSnapshot;
import com.athena.run.enums.RunStatus;
import com.athena.run.model.RunSnapshotModels.RunSkillSnapshot;
import com.athena.run.model.RunSnapshotModels.RunToolSnapshot;
import com.athena.run.model.RunSnapshotModels.RunUsage;
import com.athena.run.typehandler.RunUsageTypeHandler;
import com.athena.session.enums.SessionOrigin;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;

/**
 * 异步执行任务持久化实体（对应 runs 表）。
 */
@TableName(value = "runs", autoResultMap = true)
public class RunEntity {

    @TableField(exist = false)
    private boolean hasReasoning;

    public boolean getHasReasoning() {
        return hasReasoning;
    }

    public void setHasReasoning(boolean hasReasoning) {
        this.hasReasoning = hasReasoning;
    }

    @TableId
    private String id;

    private String sessionId;
    private String ownerId;
    private RunStatus status;
    private String triggerMessageId;
    private Long contextCutoffSequence;
    private String retryOfRunId;
    private String modelProfileId;

    @TableField(exist = false)
    private ModelSnapshot modelSnapshot;

    private String mainPromptVersionId;
    private String compressionPromptVersionId;
    private String compressionPolicyVersionId;

    @TableField(exist = false)
    private RunSkillSnapshot skillSnapshot;

    @TableField(exist = false)
    private List<String> inputFileIds;

    @TableField(exist = false)
    private List<String> knowledgeBaseIds;

    @TableField(exist = false)
    private RunToolSnapshot toolSnapshot;

    private String authSessionId;
    private Long llmRequestCount;
    private Long eventSequence;
    private Long executionEpoch;
    private String workerId;
    private Instant leaseExpiresAt;
    private Instant executionStartedAt;
    private Instant executionDeadlineAt;
    private Instant queuedAt;
    private Instant firstStartedAt;
    private Instant finishedAt;
    private Instant createdAt;
    private Instant updatedAt;
    private Instant cancelRequestedAt;
    private String errorCode;
    private String responseMessageId;

    @TableField(typeHandler = RunUsageTypeHandler.class)
    private RunUsage usage;

    private String parentRunId;
    private String rootRunId;
    private String parentProtocolToolCallId;
    private Integer depth;
    private String subagentProfileId;
    private String subagentSlug;
    private String subagentName;

    @TableField(exist = false)
    private String subagentSystemPrompt;

    private Integer maxLlmRequests;
    private Integer timeoutSeconds;
    private SessionOrigin origin;
    private String evalTrialId;

    public String getId() {
        return id;
    }

    /**
     * 将 run_snapshots 表中的只读快照字段回填到内存实体。
     */
    public void applySnapshot(RunSnapshotEntity snapshot) {
        if (snapshot == null) {
            return;
        }
        this.modelSnapshot = snapshot.getModelSnapshot();
        this.skillSnapshot = snapshot.getSkillSnapshot();
        this.toolSnapshot = snapshot.getToolSnapshot();
        this.inputFileIds = snapshot.getInputFileIds();
        this.knowledgeBaseIds = snapshot.getKnowledgeBaseIds();
        this.subagentSystemPrompt = snapshot.getSubagentSystemPrompt();
    }

    public void setId(String id) {
        this.id = id;
    }

    public String getSessionId() {
        return sessionId;
    }

    public void setSessionId(String sessionId) {
        this.sessionId = sessionId;
    }

    public String getOwnerId() {
        return ownerId;
    }

    public void setOwnerId(String ownerId) {
        this.ownerId = ownerId;
    }

    public RunStatus getStatus() {
        return status;
    }

    public void setStatus(RunStatus status) {
        this.status = status;
    }

    public String getTriggerMessageId() {
        return triggerMessageId;
    }

    public void setTriggerMessageId(String triggerMessageId) {
        this.triggerMessageId = triggerMessageId;
    }

    public Long getContextCutoffSequence() {
        return contextCutoffSequence;
    }

    public void setContextCutoffSequence(Long contextCutoffSequence) {
        this.contextCutoffSequence = contextCutoffSequence;
    }

    public String getRetryOfRunId() {
        return retryOfRunId;
    }

    public void setRetryOfRunId(String retryOfRunId) {
        this.retryOfRunId = retryOfRunId;
    }

    public String getModelProfileId() {
        return modelProfileId;
    }

    public void setModelProfileId(String modelProfileId) {
        this.modelProfileId = modelProfileId;
    }

    public ModelSnapshot getModelSnapshot() {
        return modelSnapshot;
    }

    public void setModelSnapshot(ModelSnapshot modelSnapshotJson) {
        this.modelSnapshot = modelSnapshotJson;
    }

    public String getMainPromptVersionId() {
        return mainPromptVersionId;
    }

    public void setMainPromptVersionId(String mainPromptVersionId) {
        this.mainPromptVersionId = mainPromptVersionId;
    }

    public String getCompressionPromptVersionId() {
        return compressionPromptVersionId;
    }

    public void setCompressionPromptVersionId(String compressionPromptVersionId) {
        this.compressionPromptVersionId = compressionPromptVersionId;
    }

    public String getCompressionPolicyVersionId() {
        return compressionPolicyVersionId;
    }

    public void setCompressionPolicyVersionId(String compressionPolicyVersionId) {
        this.compressionPolicyVersionId = compressionPolicyVersionId;
    }

    public RunSkillSnapshot getSkillSnapshot() {
        return skillSnapshot;
    }

    public void setSkillSnapshot(RunSkillSnapshot skillSnapshot) {
        this.skillSnapshot = skillSnapshot;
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

    public RunToolSnapshot getToolSnapshot() {
        return toolSnapshot;
    }

    public void setToolSnapshot(RunToolSnapshot toolSnapshot) {
        this.toolSnapshot = toolSnapshot;
    }

    public String getAuthSessionId() {
        return authSessionId;
    }

    public void setAuthSessionId(String authSessionId) {
        this.authSessionId = authSessionId;
    }

    public Long getLlmRequestCount() {
        return llmRequestCount;
    }

    public void setLlmRequestCount(Long llmRequestCount) {
        this.llmRequestCount = llmRequestCount;
    }

    public Long getEventSequence() {
        return eventSequence;
    }

    public void setEventSequence(Long eventSequence) {
        this.eventSequence = eventSequence;
    }

    public Long getExecutionEpoch() {
        return executionEpoch;
    }

    public void setExecutionEpoch(Long executionEpoch) {
        this.executionEpoch = executionEpoch;
    }

    public String getWorkerId() {
        return workerId;
    }

    public void setWorkerId(String workerId) {
        this.workerId = workerId;
    }

    public Instant getLeaseExpiresAt() {
        return leaseExpiresAt;
    }

    public void setLeaseExpiresAt(Instant leaseExpiresAt) {
        this.leaseExpiresAt = leaseExpiresAt;
    }

    public Instant getExecutionStartedAt() {
        return executionStartedAt;
    }

    public void setExecutionStartedAt(Instant executionStartedAt) {
        this.executionStartedAt = executionStartedAt;
    }

    public Instant getExecutionDeadlineAt() {
        return executionDeadlineAt;
    }

    public void setExecutionDeadlineAt(Instant executionDeadlineAt) {
        this.executionDeadlineAt = executionDeadlineAt;
    }

    public Instant getQueuedAt() {
        return queuedAt;
    }

    public void setQueuedAt(Instant queuedAt) {
        this.queuedAt = queuedAt;
    }

    public Instant getFirstStartedAt() {
        return firstStartedAt;
    }

    public void setFirstStartedAt(Instant firstStartedAt) {
        this.firstStartedAt = firstStartedAt;
    }

    public Instant getFinishedAt() {
        return finishedAt;
    }

    public void setFinishedAt(Instant finishedAt) {
        this.finishedAt = finishedAt;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }

    public void setCreatedAt(Instant createdAt) {
        this.createdAt = createdAt;
    }

    public Instant getUpdatedAt() {
        return updatedAt;
    }

    public void setUpdatedAt(Instant updatedAt) {
        this.updatedAt = updatedAt;
    }

    public Instant getCancelRequestedAt() {
        return cancelRequestedAt;
    }

    public void setCancelRequestedAt(Instant cancelRequestedAt) {
        this.cancelRequestedAt = cancelRequestedAt;
    }

    public String getErrorCode() {
        return errorCode;
    }

    public void setErrorCode(String errorCode) {
        this.errorCode = errorCode;
    }

    public String getResponseMessageId() {
        return responseMessageId;
    }

    public void setResponseMessageId(String responseMessageId) {
        this.responseMessageId = responseMessageId;
    }

    public RunUsage getUsage() {
        return usage;
    }

    public void setUsage(RunUsage usage) {
        this.usage = usage;
    }

    public String getParentRunId() {
        return parentRunId;
    }

    public void setParentRunId(String parentRunId) {
        this.parentRunId = parentRunId;
    }

    public String getRootRunId() {
        return rootRunId;
    }

    public void setRootRunId(String rootRunId) {
        this.rootRunId = rootRunId;
    }

    public String getParentProtocolToolCallId() {
        return parentProtocolToolCallId;
    }

    public void setParentProtocolToolCallId(String parentProtocolToolCallId) {
        this.parentProtocolToolCallId = parentProtocolToolCallId;
    }

    public Integer getDepth() {
        return depth;
    }

    public void setDepth(Integer depth) {
        this.depth = depth;
    }

    public String getSubagentProfileId() {
        return subagentProfileId;
    }

    public void setSubagentProfileId(String subagentProfileId) {
        this.subagentProfileId = subagentProfileId;
    }

    public String getSubagentSlug() {
        return subagentSlug;
    }

    public void setSubagentSlug(String subagentSlug) {
        this.subagentSlug = subagentSlug;
    }

    public String getSubagentName() {
        return subagentName;
    }

    public void setSubagentName(String subagentName) {
        this.subagentName = subagentName;
    }

    public String getSubagentSystemPrompt() {
        return subagentSystemPrompt;
    }

    public void setSubagentSystemPrompt(String subagentSystemPrompt) {
        this.subagentSystemPrompt = subagentSystemPrompt;
    }

    public Integer getMaxLlmRequests() {
        return maxLlmRequests;
    }

    public void setMaxLlmRequests(Integer maxLlmRequests) {
        this.maxLlmRequests = maxLlmRequests;
    }

    public Integer getTimeoutSeconds() {
        return timeoutSeconds;
    }

    public void setTimeoutSeconds(Integer timeoutSeconds) {
        this.timeoutSeconds = timeoutSeconds;
    }

    public SessionOrigin getOrigin() {
        return origin;
    }

    public void setOrigin(SessionOrigin origin) {
        this.origin = origin;
    }

    public String getEvalTrialId() {
        return evalTrialId;
    }

    public void setEvalTrialId(String evalTrialId) {
        this.evalTrialId = evalTrialId;
    }

    public boolean isSubagent() {
        return depth != null && depth > 0;
    }

    public long effectiveEpoch(long defaultEpoch) {
        return executionEpoch != null ? executionEpoch : defaultEpoch;
    }

    /**
     * 构造处于 queued 初始状态的 Run 实体并填充公共初始字段。
     */
    public static RunEntity newQueued(
            String id,
            String sessionId,
            String ownerId,
            String triggerMessageId,
            Long contextCutoffSequence,
            String modelProfileId,
            ModelSnapshot modelSnapshot,
            String mainPromptVersionId,
            String compressionPromptVersionId,
            String compressionPolicyVersionId,
            List<String> inputFileIds,
            List<String> knowledgeBaseIds,
            String authSessionId,
            String rootRunId,
            int depth,
            Instant now) {
        RunEntity run = new RunEntity();
        run.setId(id);
        run.setSessionId(sessionId);
        run.setOwnerId(ownerId);
        run.setStatus(RunStatus.QUEUED);
        run.setTriggerMessageId(triggerMessageId);
        run.setContextCutoffSequence(contextCutoffSequence);
        run.setModelProfileId(modelProfileId);
        run.setModelSnapshot(modelSnapshot);
        run.setMainPromptVersionId(mainPromptVersionId);
        run.setCompressionPromptVersionId(compressionPromptVersionId);
        run.setCompressionPolicyVersionId(compressionPolicyVersionId);
        run.setInputFileIds(inputFileIds != null ? inputFileIds : List.of());
        run.setKnowledgeBaseIds(knowledgeBaseIds);
        run.setAuthSessionId(authSessionId);
        run.setLlmRequestCount(0L);
        run.setEventSequence(0L);
        run.setExecutionEpoch(0L);
        run.setQueuedAt(now);
        run.setCreatedAt(now);
        run.setUpdatedAt(now);
        run.setUsage(RunUsage.EMPTY);
        run.setRootRunId(rootRunId != null ? rootRunId : id);
        run.setDepth(depth);
        run.setOrigin(SessionOrigin.USER);
        return run;
    }
}
