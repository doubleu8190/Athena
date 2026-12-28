package com.athena.run.graph;

import com.athena.access.enums.ResourceType;
import com.athena.access.model.AccessModels.ResourceAccessTarget;
import com.athena.access.service.AccessPolicyService;
import com.athena.file.mapper.SessionFileMapper;
import com.athena.common.policy.CapabilityPolicy;
import com.athena.graph.middleware.tool.PolicyIntersectionInterceptor.ResourceAccessPort;
import com.athena.graph.middleware.tool.ToolInvocation;
import com.athena.knowledge.entity.KnowledgeBaseEntity;
import com.athena.knowledge.mapper.KnowledgeBaseMapper;
import com.athena.tool.runtime.ToolExecutionBridge;
import com.athena.tool.runtime.ToolOptions;
import com.athena.tool.runtime.ToolRunView;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import org.springframework.lang.Nullable;

/**
 * 基于当前运行视图、访问控制策略及资源映射表的工具资源访问校验端口。
 * <p>构造参数中可选依赖缺失时采用 fail-closed 策略，涉及对应资源类型的访问一律拒绝。
 */
public final class AthenaResourceAccessPort implements ResourceAccessPort {

    private final @Nullable ToolExecutionBridge toolBridge;
    private final @Nullable ToolRunView runView;
    private final ToolOptions toolOptions;
    private final @Nullable AccessPolicyService accessPolicyService;
    private final @Nullable KnowledgeBaseMapper knowledgeBaseMapper;
    private final @Nullable SessionFileMapper sessionFileMapper;

    public AthenaResourceAccessPort(
            @Nullable ToolExecutionBridge toolBridge,
            @Nullable ToolRunView runView,
            @Nullable ToolOptions toolOptions,
            @Nullable AccessPolicyService accessPolicyService,
            @Nullable KnowledgeBaseMapper knowledgeBaseMapper,
            @Nullable SessionFileMapper sessionFileMapper) {
        this.toolBridge = toolBridge;
        this.runView = runView;
        this.toolOptions = toolOptions != null ? toolOptions : ToolOptions.DEFAULT;
        this.accessPolicyService = accessPolicyService;
        this.knowledgeBaseMapper = knowledgeBaseMapper;
        this.sessionFileMapper = sessionFileMapper;
    }

    @Override
    public boolean canAccess(String actorId, ToolInvocation invocation) {
        if (invocation == null) {
            return false;
        }
        String effectiveActorId = firstNonBlank(actorId, runView != null ? runView.ownerId() : null);
        if (effectiveActorId == null) {
            return false;
        }
        if (runView != null && runView.ownerId() != null && !runView.ownerId().isBlank()
                && !effectiveActorId.equals(runView.ownerId())) {
            return false;
        }
        if (toolBridge != null && runView != null) {
            if (toolBridge.findDescriptor(runView, invocation.functionName(), toolOptions).isEmpty()) {
                return false;
            }
        }

        Map<String, Object> args = invocation.arguments() == null ? Map.of() : invocation.arguments();
        if (!checkSessionAndThreadScope(args, invocation)) {
            return false;
        }
        if (!checkKnowledgeBaseAccess(effectiveActorId, args, invocation.effectivePolicy())) {
            return false;
        }
        return checkFileAccess(effectiveActorId, args);
    }

    private boolean checkSessionAndThreadScope(Map<String, Object> args, ToolInvocation invocation) {
        Set<String> argSessionIds = collectIdsRecursive(args, Set.of("session_id", "session_ids"));
        if (!argSessionIds.isEmpty()) {
            if (runView == null || runView.sessionId() == null || runView.sessionId().isBlank()) {
                return false;
            }
            for (String argSessionId : argSessionIds) {
                if (!argSessionId.equals(runView.sessionId())) {
                    return false;
                }
            }
        }
        Set<String> argThreadIds = collectIdsRecursive(args, Set.of("thread_id", "thread_ids"));
        if (!argThreadIds.isEmpty()) {
            if (invocation.nodeContext() == null
                    || invocation.nodeContext().threadId() == null
                    || invocation.nodeContext().threadId().isBlank()) {
                return false;
            }
            for (String argThreadId : argThreadIds) {
                if (!argThreadId.equals(invocation.nodeContext().threadId())) {
                    return false;
                }
            }
        }
        return true;
    }

    private boolean checkKnowledgeBaseAccess(
            String actorId, Map<String, Object> args, CapabilityPolicy policy) {
        Set<String> kbIds = collectIdsRecursive(
                args, Set.of("knowledge_base_id", "kb_id", "knowledge_base_ids", "kb_ids"));
        if (kbIds.isEmpty()) {
            return true;
        }
        if (knowledgeBaseMapper == null || accessPolicyService == null) {
            return false;
        }
        for (String kbId : kbIds) {
            if (policy != null && policy.dataBoundary() != null
                    && !policy.dataBoundary().allowsKnowledgeBase(kbId)) {
                return false;
            }
            KnowledgeBaseEntity kb = knowledgeBaseMapper.selectById(kbId);
            if (kb == null || kb.getDeletedAt() != null) {
                return false;
            }
            ResourceAccessTarget target = new ResourceAccessTarget(
                    ResourceType.KNOWLEDGE_BASE,
                    kb.getId(),
                    kb.getVisibilityScope(),
                    kb.getOwnerId(),
                    kb.getOwnerDepartmentId());
            if (!accessPolicyService.canReadTarget(actorId, target)) {
                return false;
            }
        }
        return true;
    }

    private boolean checkFileAccess(String actorId, Map<String, Object> args) {
        Set<String> fileIds = collectIdsRecursive(args, Set.of("file_id", "file_ids", "input_file_ids"));
        if (fileIds.isEmpty()) {
            return true;
        }
        if (sessionFileMapper == null || runView == null || runView.sessionId() == null) {
            return false;
        }
        for (String fileId : fileIds) {
            if (sessionFileMapper.getVisible(runView.sessionId(), actorId, fileId) == null) {
                return false;
            }
        }
        return true;
    }

    private static Set<String> collectIdsRecursive(Map<String, Object> args, Set<String> targetKeys) {
        Set<String> ids = new LinkedHashSet<>();
        collectRecursive(args, targetKeys, ids, 0);
        return ids;
    }

    private static void collectRecursive(
            Object node, Set<String> targetKeys, Set<String> out, int depth) {
        if (node == null || depth > 16) {
            return;
        }
        if (node instanceof Map<?, ?> map) {
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                String key = entry.getKey() == null ? "" : String.valueOf(entry.getKey());
                Object val = entry.getValue();
                if (targetKeys.contains(key)) {
                    extractIdValues(val, out);
                }
                if (val instanceof Map<?, ?> || val instanceof Collection<?>) {
                    collectRecursive(val, targetKeys, out, depth + 1);
                }
            }
        } else if (node instanceof Collection<?> col) {
            for (Object item : col) {
                if (item instanceof Map<?, ?> || item instanceof Collection<?>) {
                    collectRecursive(item, targetKeys, out, depth + 1);
                }
            }
        }
    }

    private static void extractIdValues(Object raw, Set<String> out) {
        if (raw instanceof String s && !s.isBlank()) {
            out.add(s.trim());
        } else if (raw instanceof Collection<?> col) {
            for (Object item : col) {
                if (item instanceof String s && !s.isBlank()) {
                    out.add(s.trim());
                }
            }
        }
    }

    private static String firstNonBlank(String primary, String fallback) {
        if (primary != null && !primary.isBlank()) {
            return primary.trim();
        }
        if (fallback != null && !fallback.isBlank()) {
            return fallback.trim();
        }
        return null;
    }
}
