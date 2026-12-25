package com.athena.graph.checkpoint.enums;

import com.baomidou.mybatisplus.annotation.EnumValue;

public enum InterruptTicketStatus {
    PENDING("PENDING"),
    APPROVED("APPROVED"),
    EDITED_APPROVED("EDITED_APPROVED"),
    REJECTED("REJECTED"),
    EXPIRED("EXPIRED"),
    CANCELLED("CANCELLED");

    @EnumValue
    private final String value;

    InterruptTicketStatus(String value) {
        this.value = value;
    }

    public String value() {
        return value;
    }
}
