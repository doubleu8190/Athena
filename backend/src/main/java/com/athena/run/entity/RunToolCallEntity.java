package com.athena.run.entity;

import com.athena.config.typehandler.JsonbMapTypeHandler;
import com.athena.run.enums.ApprovalDecision;
import com.athena.run.enums.RunToolCallStatus;
import com.athena.run.enums.ToolKind;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import java.time.Instant;
import java.util.Map;

/**
 * Run 工具调用与审批状态实体（对应 run_tool_calls 表）。
 */
@TableName(value = "run_tool_calls", autoResultMap = true)
public class RunToolCallEntity {

    @TableId
    private String id;

    private String runId;
    private String sessionId;
    private String toolCallId;
    private Long ordinal;
    private String toolId;
    private ToolKind toolKind;
    private String functionName;
    private Long executionEpoch;
    private RunToolCallStatus status;
    private String callMessageId;
    private String resultMessageId;
    private Boolean requiresApproval;
    private Instant requestedAt;
    private ApprovalDecision approvalDecision;
    private Instant approvalDecidedAt;
    private Instant startedAt;
    private Instant finishedAt;
    private String safeErrorCode;

    @TableField(typeHandler = JsonbMapTypeHandler.class)
    private Map<String, Object> outcome;

    @TableField(typeHandler = JsonbMapTypeHandler.class)
    private Map<String, Object> safeSkillProjection;

    private Long round;
    private Boolean mocked;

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

    public String getToolCallId() {
        return toolCallId;
    }

    public void setToolCallId(String toolCallId) {
        this.toolCallId = toolCallId;
    }

    public Long getOrdinal() {
        return ordinal;
    }

    public void setOrdinal(Long ordinal) {
        this.ordinal = ordinal;
    }

    public String getToolId() {
        return toolId;
    }

    public void setToolId(String toolId) {
        this.toolId = toolId;
    }

    public ToolKind getToolKind() {
        return toolKind;
    }

    public void setToolKind(ToolKind toolKind) {
        this.toolKind = toolKind;
    }

    public String getFunctionName() {
        return functionName;
    }

    public void setFunctionName(String functionName) {
        this.functionName = functionName;
    }

    public Long getExecutionEpoch() {
        return executionEpoch;
    }

    public void setExecutionEpoch(Long executionEpoch) {
        this.executionEpoch = executionEpoch;
    }

    public RunToolCallStatus getStatus() {
        return status;
    }

    public void setStatus(RunToolCallStatus status) {
        this.status = status;
    }

    public String getCallMessageId() {
        return callMessageId;
    }

    public void setCallMessageId(String callMessageId) {
        this.callMessageId = callMessageId;
    }

    public String getResultMessageId() {
        return resultMessageId;
    }

    public void setResultMessageId(String resultMessageId) {
        this.resultMessageId = resultMessageId;
    }

    public Boolean getRequiresApproval() {
        return requiresApproval;
    }

    public void setRequiresApproval(Boolean requiresApproval) {
        this.requiresApproval = requiresApproval;
    }

    public Instant getRequestedAt() {
        return requestedAt;
    }

    public void setRequestedAt(Instant requestedAt) {
        this.requestedAt = requestedAt;
    }

    public ApprovalDecision getApprovalDecision() {
        return approvalDecision;
    }

    public void setApprovalDecision(ApprovalDecision approvalDecision) {
        this.approvalDecision = approvalDecision;
    }

    public Instant getApprovalDecidedAt() {
        return approvalDecidedAt;
    }

    public void setApprovalDecidedAt(Instant approvalDecidedAt) {
        this.approvalDecidedAt = approvalDecidedAt;
    }

    public Instant getStartedAt() {
        return startedAt;
    }

    public void setStartedAt(Instant startedAt) {
        this.startedAt = startedAt;
    }

    public Instant getFinishedAt() {
        return finishedAt;
    }

    public void setFinishedAt(Instant finishedAt) {
        this.finishedAt = finishedAt;
    }

    public String getSafeErrorCode() {
        return safeErrorCode;
    }

    public void setSafeErrorCode(String safeErrorCode) {
        this.safeErrorCode = safeErrorCode;
    }

    public Map<String, Object> getOutcome() {
        return outcome;
    }

    public void setOutcome(Map<String, Object> outcome) {
        this.outcome = outcome;
    }

    public Map<String, Object> getSafeSkillProjection() {
        return safeSkillProjection;
    }

    public void setSafeSkillProjection(Map<String, Object> safeSkillProjection) {
        this.safeSkillProjection = safeSkillProjection;
    }

    public Long getRound() {
        return round;
    }

    public void setRound(Long round) {
        this.round = round;
    }

    public Boolean getMocked() {
        return mocked;
    }

    public void setMocked(Boolean mocked) {
        this.mocked = mocked;
    }
}
