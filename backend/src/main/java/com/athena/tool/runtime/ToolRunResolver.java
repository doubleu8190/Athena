package com.athena.tool.runtime;

import java.util.Optional;

/**
 * 按 runId 解析并水合工具执行所需 Run 只读视图的端口接口。
 */
@FunctionalInterface
public interface ToolRunResolver {

    Optional<ToolRunView> resolveByRunId(String runId);
}
