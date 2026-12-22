package com.athena.run.entity;

import com.athena.config.typehandler.StringListJsonbTypeHandler;
import com.athena.run.enums.RunInputRequestStatus;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import java.time.Instant;
import java.util.List;

/**
 * Run 补充输入澄清请求实体（对应 run_input_requests 表）。
 */
@TableName(value = "run_input_requests", autoResultMap = true)
public class RunInputRequestEntity {

    @TableId
    private String id;

    private String runId;
    private String sessionId;
    private String questionMessageId;
    private String protocolToolCallId;

    @TableField(value = "options_json", typeHandler = StringListJsonbTypeHandler.class)
    private List<String> options;

    private Boolean allowMultiple;
    private RunInputRequestStatus status;
    private String answerMessageId;
    private Instant createdAt;
    private Instant answeredAt;
    private Instant closedAt;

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

    public String getQuestionMessageId() {
        return questionMessageId;
    }

    public void setQuestionMessageId(String questionMessageId) {
        this.questionMessageId = questionMessageId;
    }

    public String getProtocolToolCallId() {
        return protocolToolCallId;
    }

    public void setProtocolToolCallId(String protocolToolCallId) {
        this.protocolToolCallId = protocolToolCallId;
    }

    public List<String> getOptions() {
        return options;
    }

    public void setOptions(List<String> options) {
        this.options = options;
    }

    public Boolean getAllowMultiple() {
        return allowMultiple;
    }

    public void setAllowMultiple(Boolean allowMultiple) {
        this.allowMultiple = allowMultiple;
    }

    public RunInputRequestStatus getStatus() {
        return status;
    }

    public void setStatus(RunInputRequestStatus status) {
        this.status = status;
    }

    public String getAnswerMessageId() {
        return answerMessageId;
    }

    public void setAnswerMessageId(String answerMessageId) {
        this.answerMessageId = answerMessageId;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }

    public void setCreatedAt(Instant createdAt) {
        this.createdAt = createdAt;
    }

    public Instant getAnsweredAt() {
        return answeredAt;
    }

    public void setAnsweredAt(Instant answeredAt) {
        this.answeredAt = answeredAt;
    }

    public Instant getClosedAt() {
        return closedAt;
    }

    public void setClosedAt(Instant closedAt) {
        this.closedAt = closedAt;
    }
}
