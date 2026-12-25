package com.athena.graph.checkpoint.enums;

import com.baomidou.mybatisplus.annotation.EnumValue;

public enum CheckpointWriteKind {
    CHANNEL_WRITE("CHANNEL_WRITE"),
    SEND("SEND"),
    GOTO("GOTO"),
    INTERRUPT("INTERRUPT"),
    TASK_COMPLETED("TASK_COMPLETED"),
    PARENT_COMMAND("PARENT_COMMAND");

    @EnumValue
    private final String value;

    CheckpointWriteKind(String value) {
        this.value = value;
    }

    public String value() {
        return value;
    }
}
