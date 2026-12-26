package com.athena.tool.runtime.builtin;

import static com.athena.tool.runtime.BuiltinToolExecutor.KNOWLEDGE_SEARCH_TOOL_ID;

import com.athena.tool.runtime.BuiltinToolExecutor.BuiltinExecutionContext;
import com.athena.tool.runtime.BuiltinToolExecutor.KnowledgeSearchHook;
import com.athena.tool.runtime.ToolExecutionBridge.ToolExecutionResult;
import java.util.Map;
import java.util.Set;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

@Component
public class KnowledgeSearchBuiltinToolHandler implements BuiltinToolHandler {

    private static final Set<String> SUPPORTED_IDENTIFIERS = Set.of(
            KNOWLEDGE_SEARCH_TOOL_ID, "knowledge_search");

    private final KnowledgeSearchHook knowledgeSearchHook;

    @Autowired
    public KnowledgeSearchBuiltinToolHandler(KnowledgeSearchHook knowledgeSearchHook) {
        this.knowledgeSearchHook = knowledgeSearchHook;
    }

    @Override
    public Set<String> supportedIdentifiers() {
        return SUPPORTED_IDENTIFIERS;
    }

    @Override
    public ToolExecutionResult execute(
            String toolIdentifier,
            BuiltinExecutionContext context,
            Map<String, Object> arguments) {
        return knowledgeSearchHook.search(context, arguments);
    }
}
