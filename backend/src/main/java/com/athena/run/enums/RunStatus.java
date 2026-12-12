package com.athena.run.enums;

import com.athena.common.enums.CodedEnum;
import com.baomidou.mybatisplus.annotation.EnumValue;
import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonValue;

/**
 * 运行任务状态枚举。
 */
public enum RunStatus implements CodedEnum {
    QUEUED("queued"),
    RUNNING("running"),
    WAITING_FOR_INPUT("waiting_for_input"),
    WAITING_FOR_APPROVAL("waiting_for_approval"),
    WAITING_FOR_SUBAGENTS("waiting_for_subagents"),
    CANCELLING("cancelling"),
    COMPLETED("completed"),
    FAILED("failed"),
    CANCELLED("cancelled");

    @EnumValue
    private final String value;

    RunStatus(String value) {
        this.value = value;
    }

    @JsonValue
    @Override
    public String value() {
        return value;
    }

    public boolean isTerminal() {
        return this == COMPLETED || this == FAILED || this == CANCELLED;
    }

    public boolean isActive() {
        return this == QUEUED
                || this == RUNNING
                || this == WAITING_FOR_INPUT
                || this == WAITING_FOR_APPROVAL
                || this == WAITING_FOR_SUBAGENTS
                || this == CANCELLING;
    }

    public boolean isTerminalOrWaiting() {
        return isTerminal()
                || this == WAITING_FOR_INPUT
                || this == WAITING_FOR_APPROVAL;
    }

    @JsonCreator
    public static RunStatus fromValue(String raw) {
        if (raw == null) {
            return null;
        }
        String normalized = raw.trim();
        for (RunStatus status : values()) {
            if (status.value.equals(normalized)) {
                return status;
            }
        }
        throw new IllegalArgumentException("run_status_invalid: " + raw);
    }
}
