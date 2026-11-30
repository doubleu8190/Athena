package com.athena.run.worker;

import java.util.List;
import java.util.Map;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.stereotype.Component;
import com.athena.run.entity.RunEntity;

/**
 * M2 默认工具桥接空实现：不注册外部工具，对未接入工具返回稳定错误结果。
 */
@Component
@ConditionalOnMissingBean(ToolExecutionBridge.class)
public class NoopToolExecutionBridge implements ToolExecutionBridge {

    @Override
    public List<Map<String, Object>> listToolsForRun(RunEntity run) {
        return List.of();
    }

    @Override
    public ToolExecutionResult executeToolCall(ToolExecutionContext context) {
        return ToolExecutionResult.error("tool_not_available", "Tool execution is not configured");
    }
}
