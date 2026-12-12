package com.athena.run.enums;

import com.athena.common.enums.CodedEnum;
import com.baomidou.mybatisplus.annotation.EnumValue;
import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonValue;

/**
 * Run 生命周期持久化事件类型枚举（对应 run_events.type）。
 */
public enum RunEventType implements CodedEnum {
    RUN_QUEUED("run_queued"),
    RUN_STARTED("run_started"),
    RUN_CANCELLING("run_cancelling"),
    RUN_CANCELLED("run_cancelled"),
    RUN_COMPLETED("run_completed"),
    RUN_FAILED("run_failed"),
    RUN_WAITING_FOR_INPUT("run_waiting_for_input"),
    RUN_WAITING_FOR_APPROVAL("run_waiting_for_approval"),
    WAITING_FOR_SUBAGENTS("waiting_for_subagents"),
    SUBAGENTS_RESUMED("subagents_resumed"),
    SUBAGENT_STATUS_CHANGED("subagent_status_changed"),
    INPUT_REQUEST_ANSWERED("input_request_answered"),
    TOOL_APPROVAL_DECIDED("tool_approval_decided"),
    TOOL_CALL_STARTED("tool_call_started"),
    TOOL_CALL_FINISHED("tool_call_finished"),
    RUN_REASONING_ROUND_SAVED("run_reasoning_round_saved"),
    CONTEXT_COMPRESSION_STARTED("context_compression_started"),
    CONTEXT_COMPRESSION_COMPLETED("context_compression_completed");

    @EnumValue
    private final String value;

    RunEventType(String value) {
        this.value = value;
    }

    @JsonValue
    @Override
    public String value() {
        return value;
    }

    @JsonCreator
    public static RunEventType fromValue(String raw) {
        if (raw == null) {
            return null;
        }
        String normalized = raw.trim();
        for (RunEventType type : values()) {
            if (type.value.equals(normalized)) {
                return type;
            }
        }
        throw new IllegalArgumentException("run_event_type_invalid: " + raw);
    }
}
