package com.athena.tool.pipeline;

import com.baomidou.mybatisplus.annotation.EnumValue;

import org.springframework.lang.Nullable;

import java.util.Locale;

/** 工具副作用对账结论：人工确认完成、确认未发生、中止以及系统补全。 */
public enum ToolEffectReconciliationAction {
    CONFIRMED("CONFIRMED"),
    NOT_OCCURRED("NOT_OCCURRED"),
    ABORTED("ABORTED"),
    SYSTEM("SYSTEM");

    @EnumValue private final String value;

    ToolEffectReconciliationAction(String value) {
        this.value = value;
    }

    public String value() {
        return value;
    }

    /**
     * 将外部字符串解析为对账结论枚举。
     *
     * @param raw 原始动作字符串，可为 null
     * @return 解析后的枚举；当 raw 为 null 时返回 null
     * @throws IllegalArgumentException 当 raw 非空但不是合法枚举值时抛出
     */
    @Nullable
    public static ToolEffectReconciliationAction fromValue(@Nullable String raw) {
        if (raw == null) {
            return null;
        }
        String normalized = raw.trim().toUpperCase(Locale.ROOT);
        for (ToolEffectReconciliationAction action : values()) {
            if (action.value.equals(normalized)) {
                return action;
            }
        }
        throw new IllegalArgumentException("tool_effect_reconciliation_action_invalid");
    }
}
