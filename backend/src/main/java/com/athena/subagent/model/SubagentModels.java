package com.athena.subagent.model;

import com.athena.access.enums.VisibilityScope;
import com.athena.common.BuiltinToolIds;
import com.athena.common.PatchField;
import com.athena.subagent.enums.AvailableToolSourceType;
import com.athena.subagent.enums.SubagentExecutionMode;
import com.athena.access.model.AccessModels.VisibilityGrant;
import com.athena.access.model.AccessModels.VisibilityGrantDto;
import com.athena.access.model.AccessModels.VisibilityGrantRequestDto;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationContext;
import com.fasterxml.jackson.databind.JavaType;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.annotation.JsonDeserialize;
import com.fasterxml.jackson.databind.deser.std.StdDeserializer;
import com.fasterxml.jackson.databind.exc.UnrecognizedPropertyException;
import jakarta.validation.constraints.NotNull;
import org.springframework.lang.Nullable;
import java.io.IOException;
import java.time.Instant;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import com.athena.subagent.entity.SubagentEntity;

/**
 * Subagent 模块领域常量与 HTTP 请求/响应 DTO 集合。
 */
public final class SubagentModels {

        private SubagentModels() {
        }

        public static final String BUILTIN_RAG_SUBAGENT_SLUG = "knowledge_rag";
        public static final String DISPATCH_SUBAGENTS_TOOL_ID = "builtin_dispatch_subagents";
        public static final String DISPATCH_SUBAGENTS_FUNCTION_NAME = "dispatch_subagents";
        public static final Set<String> FORBIDDEN_TOOL_IDS = Set.of(DISPATCH_SUBAGENTS_TOOL_ID,
                        DISPATCH_SUBAGENTS_FUNCTION_NAME);
        public static final Set<String> RESERVED_SUBAGENT_SLUGS = Set.of("main", "default", "system", "subagent");
        public static final Pattern SUBAGENT_SLUG_PATTERN = Pattern.compile("^[a-z0-9][a-z0-9_-]{1,62}[a-z0-9]$");

        public static final int MAX_SUBAGENT_NAME_LENGTH = 100;
        public static final int MAX_SUBAGENT_DESCRIPTION_LENGTH = 1000;
        public static final int MAX_SUBAGENT_SYSTEM_PROMPT_LENGTH = 32_000;
        public static final int MAX_SUBAGENT_ALLOWED_TOOLS = 100;
        public static final int MIN_SUBAGENT_MAX_LLM_REQUESTS = 1;
        public static final int MAX_SUBAGENT_MAX_LLM_REQUESTS = 50;
        public static final int MIN_SUBAGENT_TIMEOUT_SECONDS = 10;
        public static final int MAX_SUBAGENT_TIMEOUT_SECONDS = 1800;
        public static final int MAX_SUBAGENT_MODEL_PROFILE_ID_LENGTH = 64;
        public static final int MAX_SUBAGENT_TOOL_ID_LENGTH = 128;
        public static final int MAX_SUBAGENT_DEPTH = 4;
        public static final int MAX_SUBAGENTS_PER_ROUND = 5;
        public static final int MAX_SUBAGENTS_PER_RUN = 10;

        public static int resolveMaxSubagentDepth(com.athena.common.policy.CapabilityPolicy policy) {
                if (policy == null) {
                        return MAX_SUBAGENT_DEPTH;
                }
                if (policy.toolPolicy().deniedTools().contains(DISPATCH_SUBAGENTS_TOOL_ID)
                                || policy.toolPolicy().deniedTools().contains(DISPATCH_SUBAGENTS_FUNCTION_NAME)) {
                        return 0;
                }
                int budgetDriven = Math.max(1, policy.budget().maxSupersteps() / 8);
                return Math.min(MAX_SUBAGENT_DEPTH, budgetDriven);
        }
        public static final String ERROR_SUBAGENT_ROUND_LIMIT_EXCEEDED = "subagent_round_dispatch_limit_exceeded";
        public static final String ERROR_SUBAGENT_TOTAL_LIMIT_EXCEEDED = "subagent_total_dispatch_limit_exceeded";

        /**
         * 启动期幂等注册内置声明式子智能体的参数对象。
         */
        public record BuiltInDeclarativeSubagentSpec(
                        String id,
                        String slug,
                        String name,
                        String description,
                        String graphSlug,
                        int maxLlmRequests,
                        int timeoutSeconds) {}

        public record SubagentResponse(
                        String id,
                        String slug,
                        String name,
                        String description,
                        String systemPrompt,
                        String modelProfileId,
                        List<String> allowedToolIds,
                        boolean enabled,
                        VisibilityScope visibilityScope,
                        String ownerDepartmentId,
                        List<VisibilityGrantDto> visibilityGrants,
                        Integer maxLlmRequests,
                        Integer timeoutSeconds,
                        SubagentExecutionMode executionMode,
                        @Nullable String graphSlug,
                        @Nullable String graphVersionId,
                        boolean isBuiltin,
                        int version,
                        String createdBy,
                        Instant createdAt,
                        Instant updatedAt) {

                public static SubagentResponse fromEntity(
                                SubagentEntity e, List<VisibilityGrant> grants) {
                        return new SubagentResponse(
                                        e.getId(),
                                        e.getSlug(),
                                        e.getName(),
                                        e.getDescription(),
                                        e.getSystemPrompt(),
                                        e.getModelProfileId(),
                                        e.getAllowedToolIds() != null
                                                        ? e.getAllowedToolIds().stream()
                                                                        .filter(id -> !BuiltinToolIds.isDefaultSubagentTool(id))
                                                                        .toList()
                                                        : List.of(),
                                        Boolean.TRUE.equals(e.getEnabled()),
                                        e.getVisibilityScope(),
                                        e.getOwnerDepartmentId(),
                                        grants != null
                                                        ? grants.stream().map(VisibilityGrantDto::fromDomain).toList()
                                                        : List.of(),
                                        e.getMaxLlmRequests(),
                                        e.getTimeoutSeconds(),
                                        e.getExecutionMode() != null ? e.getExecutionMode() : SubagentExecutionMode.REACT,
                                        e.getGraphSlug(),
                                        e.getGraphVersionId(),
                                        Boolean.TRUE.equals(e.getIsBuiltin()),
                                        e.getVersion() != null ? e.getVersion() : 1,
                                        e.getCreatedBy(),
                                        e.getCreatedAt(),
                                        e.getUpdatedAt());
                }
        }

        public record SubagentListResponse(
                        List<SubagentResponse> items, long total, int offset, int limit) {
        }

        public record SubagentCreateRequest(
                        @NotNull String slug,
                        @NotNull String name,
                        @NotNull String description,
                        @Nullable String systemPrompt,
                        String modelProfileId,
                        List<String> allowedToolIds,
                        Boolean enabled,
                        Integer maxLlmRequests,
                        Integer timeoutSeconds,
                        VisibilityScope visibilityScope,
                        String ownerDepartmentId,
                        List<VisibilityGrantRequestDto> visibilityGrants,
                        @Nullable SubagentExecutionMode executionMode,
                        @Nullable String graphSlug,
                        @Nullable String graphVersionId) {
        }

        @JsonDeserialize(using = SubagentUpdateRequestDeserializer.class)
        public record SubagentUpdateRequest(
                        @NotNull Integer version,
                        String slug,
                        String name,
                        String description,
                        String systemPrompt,
                        String modelProfileId,
                        List<String> allowedToolIds,
                        Integer maxLlmRequests,
                        Integer timeoutSeconds,
                        VisibilityScope visibilityScope,
                        String ownerDepartmentId,
                        List<VisibilityGrantRequestDto> visibilityGrants,
                        @Nullable SubagentExecutionMode executionMode,
                        PatchField<String> graphSlug,
                        PatchField<String> graphVersionId) {

                public SubagentUpdateRequest {
                        graphSlug = PatchField.normalize(graphSlug);
                        graphVersionId = PatchField.normalize(graphVersionId);
                }
        }

        static final class SubagentUpdateRequestDeserializer
                        extends StdDeserializer<SubagentUpdateRequest> {

                private static final String FIELD_VERSION = "version";
                private static final String FIELD_SLUG = "slug";
                private static final String FIELD_NAME = "name";
                private static final String FIELD_DESCRIPTION = "description";
                private static final String FIELD_SYSTEM_PROMPT = "system_prompt";
                private static final String FIELD_MODEL_PROFILE_ID = "model_profile_id";
                private static final String FIELD_ALLOWED_TOOL_IDS = "allowed_tool_ids";
                private static final String FIELD_MAX_LLM_REQUESTS = "max_llm_requests";
                private static final String FIELD_TIMEOUT_SECONDS = "timeout_seconds";
                private static final String FIELD_VISIBILITY_SCOPE = "visibility_scope";
                private static final String FIELD_OWNER_DEPARTMENT_ID = "owner_department_id";
                private static final String FIELD_VISIBILITY_GRANTS = "visibility_grants";
                private static final String FIELD_EXECUTION_MODE = "execution_mode";
                private static final String FIELD_GRAPH_SLUG = "graph_slug";
                private static final String FIELD_GRAPH_VERSION_ID = "graph_version_id";

                private static final List<Object> KNOWN_FIELDS =
                                List.of(
                                                FIELD_VERSION,
                                                FIELD_SLUG,
                                                FIELD_NAME,
                                                FIELD_DESCRIPTION,
                                                FIELD_SYSTEM_PROMPT,
                                                FIELD_MODEL_PROFILE_ID,
                                                FIELD_ALLOWED_TOOL_IDS,
                                                FIELD_MAX_LLM_REQUESTS,
                                                FIELD_TIMEOUT_SECONDS,
                                                FIELD_VISIBILITY_SCOPE,
                                                FIELD_OWNER_DEPARTMENT_ID,
                                                FIELD_VISIBILITY_GRANTS,
                                                FIELD_EXECUTION_MODE,
                                                FIELD_GRAPH_SLUG,
                                                FIELD_GRAPH_VERSION_ID);

                SubagentUpdateRequestDeserializer() {
                        super(SubagentUpdateRequest.class);
                }

                @Override
                public SubagentUpdateRequest deserialize(JsonParser p, DeserializationContext ctxt)
                                throws IOException {
                        JsonNode root = p.readValueAsTree();
                        if (root == null || !root.isObject()) {
                                return (SubagentUpdateRequest)
                                                ctxt.handleUnexpectedToken(
                                                                SubagentUpdateRequest.class, p);
                        }
                        Builder builder = new Builder();
                        Iterator<Map.Entry<String, JsonNode>> fields = root.fields();
                        while (fields.hasNext()) {
                                Map.Entry<String, JsonNode> entry = fields.next();
                                if (!builder.apply(entry.getKey(), entry.getValue(), ctxt)) {
                                        throw UnrecognizedPropertyException.from(
                                                        p,
                                                        SubagentUpdateRequest.class,
                                                        entry.getKey(),
                                                        KNOWN_FIELDS);
                                }
                        }
                        return builder.build();
                }

                private static final class Builder {
                        private Integer version;
                        private String slug;
                        private String name;
                        private String description;
                        private String systemPrompt;
                        private String modelProfileId;
                        private List<String> allowedToolIds;
                        private Integer maxLlmRequests;
                        private Integer timeoutSeconds;
                        private VisibilityScope visibilityScope;
                        private String ownerDepartmentId;
                        private List<VisibilityGrantRequestDto> visibilityGrants;
                        private SubagentExecutionMode executionMode;
                        private PatchField<String> graphSlug = PatchField.absent();
                        private PatchField<String> graphVersionId = PatchField.absent();

                        boolean apply(String key, JsonNode val, DeserializationContext ctxt)
                                        throws IOException {
                                return applyBasicField(key, val, ctxt)
                                                || applyPolicyAndGraphField(key, val, ctxt);
                        }

                        private boolean applyBasicField(
                                        String key, JsonNode val, DeserializationContext ctxt)
                                        throws IOException {
                                switch (key) {
                                        case FIELD_VERSION ->
                                                        version = readNullable(val, ctxt, Integer.class);
                                        case FIELD_SLUG -> slug = readNullable(val, ctxt, String.class);
                                        case FIELD_NAME -> name = readNullable(val, ctxt, String.class);
                                        case FIELD_DESCRIPTION ->
                                                        description = readNullable(val, ctxt, String.class);
                                        case FIELD_SYSTEM_PROMPT ->
                                                        systemPrompt = readNullable(val, ctxt, String.class);
                                        case FIELD_MODEL_PROFILE_ID ->
                                                        modelProfileId = readNullable(val, ctxt, String.class);
                                        case FIELD_MAX_LLM_REQUESTS ->
                                                        maxLlmRequests = readNullable(val, ctxt, Integer.class);
                                        case FIELD_TIMEOUT_SECONDS ->
                                                        timeoutSeconds = readNullable(val, ctxt, Integer.class);
                                        default -> {
                                                return false;
                                        }
                                }
                                return true;
                        }

                        private boolean applyPolicyAndGraphField(
                                        String key, JsonNode val, DeserializationContext ctxt)
                                        throws IOException {
                                switch (key) {
                                        case FIELD_ALLOWED_TOOL_IDS ->
                                                        allowedToolIds = readList(val, ctxt, String.class);
                                        case FIELD_VISIBILITY_SCOPE ->
                                                        visibilityScope = readNullable(val, ctxt, VisibilityScope.class);
                                        case FIELD_OWNER_DEPARTMENT_ID ->
                                                        ownerDepartmentId = readNullable(val, ctxt, String.class);
                                        case FIELD_VISIBILITY_GRANTS ->
                                                        visibilityGrants = readList(
                                                                        val, ctxt, VisibilityGrantRequestDto.class);
                                        case FIELD_EXECUTION_MODE ->
                                                        executionMode = readNullable(
                                                                        val, ctxt, SubagentExecutionMode.class);
                                        case FIELD_GRAPH_SLUG -> graphSlug = readPatchString(val, ctxt);
                                        case FIELD_GRAPH_VERSION_ID ->
                                                        graphVersionId = readPatchString(val, ctxt);
                                        default -> {
                                                return false;
                                        }
                                }
                                return true;
                        }

                        SubagentUpdateRequest build() {
                                return new SubagentUpdateRequest(
                                                version,
                                                slug,
                                                name,
                                                description,
                                                systemPrompt,
                                                modelProfileId,
                                                allowedToolIds,
                                                maxLlmRequests,
                                                timeoutSeconds,
                                                visibilityScope,
                                                ownerDepartmentId,
                                                visibilityGrants,
                                                executionMode,
                                                graphSlug,
                                                graphVersionId);
                        }
                }

                @Nullable
                private static <T> T readNullable(
                                JsonNode node, DeserializationContext ctxt, Class<T> type)
                                throws IOException {
                        return node == null || node.isNull() ? null : ctxt.readTreeAsValue(node, type);
                }

                @Nullable
                private static <T> List<T> readList(
                                JsonNode node, DeserializationContext ctxt, Class<T> elementType)
                                throws IOException {
                        if (node == null || node.isNull()) {
                                return null;
                        }
                        JavaType listType =
                                        ctxt.getTypeFactory()
                                                        .constructCollectionType(List.class, elementType);
                        return ctxt.readTreeAsValue(node, listType);
                }

                private static PatchField<String> readPatchString(
                                JsonNode node, DeserializationContext ctxt) throws IOException {
                        if (node == null || node.isNull()) {
                                return PatchField.cleared();
                        }
                        return PatchField.of(ctxt.readTreeAsValue(node, String.class));
                }
        }

        public record SubagentEnabledRequest(@NotNull Boolean enabled) {
        }

        public record AvailableToolItemResponse(
                        String toolId,
                        String name,
                        String description,
                        AvailableToolSourceType sourceType,
                        boolean requiresApproval,
                        String serverId,
                        String serverName) {
        }

        public record AvailableToolGroupResponse(
                        String groupKey, String label, List<AvailableToolItemResponse> items) {
        }

        public record SubagentAvailableToolsResponse(List<AvailableToolGroupResponse> groups) {
        }
}
