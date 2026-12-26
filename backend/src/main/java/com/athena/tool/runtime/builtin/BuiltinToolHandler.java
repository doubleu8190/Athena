package com.athena.tool.runtime.builtin;

import com.athena.tool.runtime.BuiltinToolExecutor.BuiltinExecutionContext;
import com.athena.tool.runtime.ToolExecutionBridge.ToolExecutionResult;
import java.util.Map;
import java.util.Set;

public interface BuiltinToolHandler {

    Set<String> supportedIdentifiers();

    ToolExecutionResult execute(
            String toolIdentifier,
            BuiltinExecutionContext context,
            Map<String, Object> arguments);
}
