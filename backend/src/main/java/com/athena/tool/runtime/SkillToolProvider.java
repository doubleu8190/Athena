package com.athena.tool.runtime;

import com.athena.common.JsonSchemaArgumentsValidator.ValidationOutcome;
import com.athena.config.JacksonConfig;
import com.athena.config.JsonSchemas;
import com.athena.file.entity.SessionFileEntity;
import com.athena.file.mapper.SessionFileMapper;
import com.athena.llm.client.LlmToolDefinition;
import com.athena.sandbox.SandboxModels;
import com.athena.sandbox.SandboxModels.SavedArtifactInfo;
import com.athena.skill.entity.SkillEntity;
import com.athena.skill.entity.SkillVersionEntity;
import com.athena.skill.enums.SkillFormat;
import com.athena.skill.model.SkillModels;
import com.athena.skill.model.SkillModels.SkillManifest;
import com.athena.skill.runtime.SkillScriptExecutor;
import com.athena.skill.runtime.SkillScriptExecutor.ScriptExecutionOutcome;
import com.athena.skill.service.SkillService;
import com.athena.tool.pipeline.ToolSideEffectLevels;
import com.athena.tool.runtime.ToolExecutionBridge.PreparedToolCall;
import com.athena.tool.runtime.ToolExecutionBridge.ToolExecutionContext;
import com.athena.tool.runtime.ToolExecutionBridge.ToolExecutionResult;
import com.athena.tool.runtime.ToolExecutionBridge.ToolInterceptTarget;
import com.athena.tool.service.ToolApprovalFormatter;
import com.athena.web.DomainException;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

@Component
public class SkillToolProvider implements ToolProvider {

    private static final Logger log = LoggerFactory.getLogger(SkillToolProvider.class);
    private static final ObjectMapper JSON_MAPPER = JacksonConfig.sharedJsonMapper();

    private static final int PROVIDER_ORDER = 40;
    private static final int MAX_SKILL_HINT_DESC_LENGTH = 80;
    private static final int MAX_PARAM_LABEL_LENGTH = 60;

    private static final String TOOL_KIND_BUILTIN = "builtin";
    private static final String TOOL_SKILL_LOAD = "skill_load";
    private static final String TOOL_SKILL_READ_RESOURCE = "skill_read_resource";
    private static final String TOOL_SKILL_EXECUTE = "skill_execute";
    private static final String SKILL_GUIDE_FILENAME = "SKILL.md";

    private static final Map<String, Object> SCHEMA_SKILL_LOAD =
            JsonSchemas.parseObject(
                    """
                    {
                      "type": "object",
                      "properties": {
                        "slug": { "type": "string", "minLength": 1, "description": "技能 slug" }
                      },
                      "required": ["slug"],
                      "additionalProperties": false
                    }
                    """);

    private static final Map<String, Object> SCHEMA_SKILL_READ_RESOURCE =
            JsonSchemas.parseObject(
                    """
                    {
                      "type": "object",
                      "properties": {
                        "slug": { "type": "string", "minLength": 1 },
                        "path": { "type": "string", "minLength": 1 }
                      },
                      "required": ["slug", "path"],
                      "additionalProperties": false
                    }
                    """);

    private static final Map<String, Object> SCHEMA_SKILL_EXECUTE =
            JsonSchemas.parseObject(
                    """
                    {
                      "type": "object",
                      "properties": {
                        "slug": { "type": "string", "minLength": 1 },
                        "script_path": { "type": "string", "minLength": 1 },
                        "parameters": { "type": "object" }
                      },
                      "required": ["slug", "script_path"],
                      "additionalProperties": false
                    }
                    """);

    private record SkillToolSpec(String toolId, String functionName, Map<String, Object> schema) {}

    private record SkillParamSummaryResult(List<Map<String, Object>> items, int hiddenCount) {
        private static final SkillParamSummaryResult EMPTY =
                new SkillParamSummaryResult(List.of(), 0);
    }

    // 汇总可见技能目录的提示词与能力标记，避免 listTools 中多层嵌套
    private record SkillCatalogSummary(
            String hint, boolean hasPackage, boolean hasScripts, boolean hasApprovalScripts) {}

    // 收敛已解析的技能调用上下文，避免在 prepare 链路透传 5~8 个位置参数
    private record ResolvedSkillCall(
            String toolName,
            SkillToolSpec spec,
            SkillEntity skill,
            SkillVersionEntity version,
            Map<String, Object> arguments) {}

    private record SkillProjectionSpec(
            String callId,
            SkillEntity skill,
            SkillVersionEntity version,
            String scriptLabel,
            String purpose,
            List<Map<String, Object>> inputFiles,
            SkillParamSummaryResult parameterSummary) {}

    private static final Map<String, SkillToolSpec> SPECS_BY_KEY = buildSpecsByKey();

    private final SkillService skillService;
    private final SkillScriptExecutor skillScriptExecutor;
    private final SessionFileMapper sessionFileMapper;
    private final ToolApprovalFormatter approvalFormatter;
    private final ToolArgumentsValidator argumentsValidator;

    public SkillToolProvider(
            SkillService skillService,
            SkillScriptExecutor skillScriptExecutor,
            SessionFileMapper sessionFileMapper,
            ToolApprovalFormatter approvalFormatter,
            ToolArgumentsValidator argumentsValidator) {
        this.skillService = skillService;
        this.skillScriptExecutor = skillScriptExecutor;
        this.sessionFileMapper = sessionFileMapper;
        this.approvalFormatter = approvalFormatter;
        this.argumentsValidator = argumentsValidator;
    }

    @Override
    public int order() {
        return PROVIDER_ORDER;
    }

    @Override
    public List<ToolDescriptor> listTools(ToolRunView run, ToolOptions options) {
        List<SkillEntity> visibleSkills =
                skillService.listEnabledSkillsForUser(run.ownerId()).stream()
                        .filter(skill -> options.allowsSkill(skill.getId()))
                        .toList();
        if (visibleSkills.isEmpty()) {
            return List.of();
        }
        Map<String, SkillVersionEntity> versionsById =
                skillService.getVersionEntitiesByIds(collectVersionIds(visibleSkills));
        SkillCatalogSummary catalog =
                summarizeSkillCatalog(visibleSkills, versionsById, run.selectedSkillIds());
        return buildSkillDescriptors(catalog);
    }

    @Override
    public boolean supports(String toolName) {
        return toolName != null && SPECS_BY_KEY.containsKey(toolName.trim());
    }

    @Override
    public PreparedToolCall prepare(ToolRunView run, ToolExecutionContext context) {
        String toolName = context.toolName().trim();
        SkillToolSpec spec = SPECS_BY_KEY.get(toolName);
        if (spec == null) {
            return PreparedToolCall.failed(
                    null,
                    TOOL_KIND_BUILTIN,
                    false,
                    ToolExecutionResult.error("tool_unavailable", "技能工具不可用。"));
        }
        ValidationOutcome validation =
                argumentsValidator.parseAndValidate(context.argumentsJson(), spec.schema());
        if (!validation.valid()) {
            return PreparedToolCall.failed(
                    spec.toolId(),
                    TOOL_KIND_BUILTIN,
                    fallbackSkillApprovalRequired(spec, context.ownerId()),
                    ToolExecutionResult.error("tool_arguments_invalid", validation.errorMessage()));
        }
        return prepareResolvedSkillCall(run, context, toolName, spec, validation.arguments());
    }

    private PreparedToolCall prepareResolvedSkillCall(
            ToolRunView run,
            ToolExecutionContext context,
            String toolName,
            SkillToolSpec spec,
            Map<String, Object> arguments) {
        SkillEntity skill = resolveVisibleSkill(context.ownerId(), arguments);
        if (skill == null || !context.options().allowsSkill(skill.getId())) {
            return PreparedToolCall.failed(
                    spec.toolId(),
                    TOOL_KIND_BUILTIN,
                    fallbackSkillApprovalRequired(spec, context.ownerId()),
                    ToolExecutionResult.error("skill_not_found", "未找到可用的技能。"));
        }
        boolean requiresApproval =
                TOOL_SKILL_EXECUTE.equals(spec.functionName())
                        && Boolean.TRUE.equals(skill.getScriptRequiresApproval());
        SkillVersionEntity version = skillService.getVersionEntity(skill.getCurrentVersionId());
        if (version == null) {
            return PreparedToolCall.failed(
                    spec.toolId(),
                    TOOL_KIND_BUILTIN,
                    requiresApproval,
                    ToolExecutionResult.error("skill_not_found", "未找到可用的技能。"));
        }
        ResolvedSkillCall resolvedCall =
                new ResolvedSkillCall(toolName, spec, skill, version, arguments);
        return switch (spec.functionName()) {
            case TOOL_SKILL_LOAD -> prepareSkillLoad(context, resolvedCall);
            case TOOL_SKILL_READ_RESOURCE -> prepareSkillReadResource(context, resolvedCall);
            default -> prepareSkillExecute(run, context, resolvedCall, requiresApproval);
        };
    }

    private PreparedToolCall prepareSkillLoad(
            ToolExecutionContext context, ResolvedSkillCall resolvedCall) {
        List<Map<String, Object>> paramSummary =
                List.of(
                        Map.of(
                                "name",
                                "slug",
                                "label",
                                "技能标识",
                                "value",
                                resolvedCall.skill().getSlug()));
        Map<String, Object> projection =
                buildSafeSkillProjection(
                        new SkillProjectionSpec(
                                context.protocolToolCallId(),
                                resolvedCall.skill(),
                                resolvedCall.version(),
                                "技能操作指南",
                                "加载已启用技能的操作指南",
                                List.of(),
                                new SkillParamSummaryResult(paramSummary, 0)));
        return PreparedToolCall.ready(
                resolvedCall.toolName(),
                resolvedCall.spec().toolId(),
                TOOL_KIND_BUILTIN,
                false,
                false,
                ToolInterceptTarget.BUILTIN,
                resolvedCall.arguments(),
                projection,
                (execContext, remainingTimeout) ->
                        executeSkillLoad(resolvedCall.skill(), resolvedCall.version()));
    }

    private PreparedToolCall prepareSkillReadResource(
            ToolExecutionContext context, ResolvedSkillCall resolvedCall) {
        String resourcePath = extractTrimmedString(resolvedCall.arguments(), "path");
        List<Map<String, Object>> paramSummary =
                List.of(
                        Map.of(
                                "name",
                                "slug",
                                "label",
                                "技能标识",
                                "value",
                                resolvedCall.skill().getSlug()),
                        Map.of("name", "path", "label", "资源路径", "value", resourcePath));
        Map<String, Object> projection =
                buildSafeSkillProjection(
                        new SkillProjectionSpec(
                                context.protocolToolCallId(),
                                resolvedCall.skill(),
                                resolvedCall.version(),
                                resourcePath.isBlank() ? "技能资源" : resourcePath,
                                "读取技能包参考资源文件",
                                List.of(),
                                new SkillParamSummaryResult(paramSummary, 0)));
        return PreparedToolCall.ready(
                resolvedCall.toolName(),
                resolvedCall.spec().toolId(),
                TOOL_KIND_BUILTIN,
                false,
                false,
                ToolInterceptTarget.BUILTIN,
                resolvedCall.arguments(),
                projection,
                (execContext, remainingTimeout) ->
                        executeSkillReadResource(
                                resolvedCall.skill(),
                                resolvedCall.version(),
                                resolvedCall.arguments()));
    }

    private PreparedToolCall prepareSkillExecute(
            ToolRunView run,
            ToolExecutionContext context,
            ResolvedSkillCall resolvedCall,
            boolean requiresApproval) {
        String scriptPath = extractTrimmedString(resolvedCall.arguments(), "script_path");
        SkillModels.SkillScriptResponse matchedScript =
                findDeclaredScript(resolvedCall.version(), scriptPath);
        if (matchedScript == null) {
            return buildMissingScriptFailure(
                    resolvedCall.spec().toolId(), requiresApproval, scriptPath);
        }
        Map<String, Object> scriptParams = extractObjectMap(resolvedCall.arguments(), "parameters");
        if (matchedScript.parameters() != null && !matchedScript.parameters().isEmpty()) {
            ValidationOutcome scriptValidation =
                    argumentsValidator.validateMap(
                            scriptParams, matchedScript.parameters(), "parameters");
            if (!scriptValidation.valid()) {
                return PreparedToolCall.failed(
                        resolvedCall.spec().toolId(),
                        TOOL_KIND_BUILTIN,
                        requiresApproval,
                        ToolExecutionResult.error(
                                "tool_arguments_invalid", scriptValidation.errorMessage()));
            }
        }
        SkillParamSummaryResult summaryResult =
                summarizeSkillScriptParameters(scriptParams, matchedScript.parameters());
        Map<String, Object> projection =
                buildSafeSkillProjection(
                        new SkillProjectionSpec(
                                context.protocolToolCallId(),
                                resolvedCall.skill(),
                                resolvedCall.version(),
                                matchedScript.label(),
                                matchedScript.purpose(),
                                resolveSafeInputFiles(run),
                                summaryResult));
        return PreparedToolCall.ready(
                resolvedCall.toolName(),
                resolvedCall.spec().toolId(),
                TOOL_KIND_BUILTIN,
                requiresApproval,
                false,
                ToolInterceptTarget.BUILTIN,
                resolvedCall.arguments(),
                projection,
                (execContext, remainingTimeout) ->
                        executeSkillScript(run, execContext, resolvedCall));
    }

    private static Map<String, SkillToolSpec> buildSpecsByKey() {
        SkillToolSpec loadSpec =
                new SkillToolSpec(
                        SkillModels.SKILL_LOAD_TOOL_ID, TOOL_SKILL_LOAD, SCHEMA_SKILL_LOAD);
        SkillToolSpec readSpec =
                new SkillToolSpec(
                        SkillModels.SKILL_READ_RESOURCE_TOOL_ID,
                        TOOL_SKILL_READ_RESOURCE,
                        SCHEMA_SKILL_READ_RESOURCE);
        SkillToolSpec execSpec =
                new SkillToolSpec(
                        SkillModels.SKILL_EXECUTE_TOOL_ID,
                        TOOL_SKILL_EXECUTE,
                        SCHEMA_SKILL_EXECUTE);
        return Map.of(
                loadSpec.toolId(), loadSpec,
                loadSpec.functionName(), loadSpec,
                readSpec.toolId(), readSpec,
                readSpec.functionName(), readSpec,
                execSpec.toolId(), execSpec,
                execSpec.functionName(), execSpec);
    }

    private static List<String> collectVersionIds(List<SkillEntity> skills) {
        List<String> versionIds = new ArrayList<>(skills.size());
        for (SkillEntity skill : skills) {
            if (skill.getCurrentVersionId() != null && !skill.getCurrentVersionId().isBlank()) {
                versionIds.add(skill.getCurrentVersionId());
            }
        }
        return versionIds;
    }

    private static SkillCatalogSummary summarizeSkillCatalog(
            List<SkillEntity> visibleSkills,
            Map<String, SkillVersionEntity> versionsById,
            Set<String> selectedSkillIds) {
        StringBuilder skillHint = new StringBuilder("加载已启用技能的操作指南。可用技能: ");
        boolean hasPackage = false;
        boolean hasScripts = false;
        boolean hasApprovalScripts = false;

        for (int index = 0; index < visibleSkills.size(); index++) {
            SkillEntity skill = visibleSkills.get(index);
            if (index > 0) {
                skillHint.append("；");
            }
            SkillManifest manifest = resolveManifest(skill, versionsById);
            appendSkillHintEntry(skillHint, skill, manifest, selectedSkillIds);

            if (skill.getFormat() != SkillFormat.PACKAGE) {
                continue;
            }
            hasPackage = true;
            if (hasDeclaredScripts(manifest)) {
                hasScripts = true;
                hasApprovalScripts =
                        hasApprovalScripts
                                || Boolean.TRUE.equals(skill.getScriptRequiresApproval());
            }
        }
        return new SkillCatalogSummary(
                skillHint.toString(), hasPackage, hasScripts, hasApprovalScripts);
    }

    private static SkillManifest resolveManifest(
            SkillEntity skill, Map<String, SkillVersionEntity> versionsById) {
        String versionId = skill.getCurrentVersionId();
        SkillVersionEntity version = versionId != null ? versionsById.get(versionId) : null;
        return version != null ? version.getManifest() : null;
    }

    private static boolean hasDeclaredScripts(SkillManifest manifest) {
        return manifest != null && !manifest.scripts().isEmpty();
    }

    private static SkillModels.SkillScriptResponse findDeclaredScript(
            SkillVersionEntity version, String scriptPath) {
        List<SkillModels.SkillScriptResponse> versionScripts =
                version.getManifest() != null ? version.getManifest().scripts() : List.of();
        return versionScripts.stream()
                .filter(script -> scriptPath.equals(script.path()))
                .findFirst()
                .orElse(null);
    }

    private static PreparedToolCall buildMissingScriptFailure(
            String toolId, boolean requiresApproval, String scriptPath) {
        if (!SandboxModels.isSupportedScriptPath(scriptPath)) {
            return PreparedToolCall.failed(
                    toolId,
                    TOOL_KIND_BUILTIN,
                    requiresApproval,
                    ToolExecutionResult.error("skill_script_path_invalid", "技能脚本路径不合法。"));
        }
        return PreparedToolCall.failed(
                toolId,
                TOOL_KIND_BUILTIN,
                requiresApproval,
                ToolExecutionResult.error("skill_script_not_found", "未找到已声明的技能脚本。"));
    }

    private static void appendSkillHintEntry(
            StringBuilder skillHint,
            SkillEntity skill,
            SkillManifest manifest,
            Set<String> selectedSkillIds) {
        String skillName =
                manifest != null && !manifest.name().isBlank()
                        ? manifest.name().trim()
                        : skill.getSlug();
        String skillDesc =
                ToolProvider.truncateHint(
                        manifest != null ? manifest.description().trim() : "",
                        MAX_SKILL_HINT_DESC_LENGTH);
        skillHint.append(skill.getSlug()).append("（").append(skillName);
        if (!skillDesc.isBlank()) {
            skillHint.append("：").append(skillDesc);
        }
        skillHint.append("）");
        if (selectedSkillIds.contains(skill.getId())) {
            skillHint.append("[项目默认/已选]");
        }
    }

    private static List<ToolDescriptor> buildSkillDescriptors(SkillCatalogSummary catalog) {
        List<ToolDescriptor> descriptors = new ArrayList<>(3);
        descriptors.add(
                new ToolDescriptor(
                        SkillModels.SKILL_LOAD_TOOL_ID,
                        TOOL_SKILL_LOAD,
                        new LlmToolDefinition(TOOL_SKILL_LOAD, catalog.hint(), SCHEMA_SKILL_LOAD),
                        false,
                        catalog.hasApprovalScripts()));
        if (catalog.hasPackage()) {
            descriptors.add(
                    new ToolDescriptor(
                            SkillModels.SKILL_READ_RESOURCE_TOOL_ID,
                            TOOL_SKILL_READ_RESOURCE,
                            new LlmToolDefinition(
                                    TOOL_SKILL_READ_RESOURCE,
                                    "读取技能包内的模板或参考文件",
                                    SCHEMA_SKILL_READ_RESOURCE),
                            false,
                            catalog.hasApprovalScripts()));
        }
        if (catalog.hasScripts()) {
            descriptors.add(
                    new ToolDescriptor(
                            SkillModels.SKILL_EXECUTE_TOOL_ID,
                            TOOL_SKILL_EXECUTE,
                            new LlmToolDefinition(
                                    TOOL_SKILL_EXECUTE,
                                    "执行已启用技能包中声明的脚本（支持 Python / Bash / Node.js）",
                                    SCHEMA_SKILL_EXECUTE),
                            catalog.hasApprovalScripts(),
                            false,
                            ToolSideEffectLevels.WRITE));
        }
        return descriptors;
    }

    private boolean fallbackSkillApprovalRequired(SkillToolSpec spec, String ownerId) {
        if (!TOOL_SKILL_EXECUTE.equals(spec.functionName()) || ownerId == null) {
            return false;
        }
        return skillService.listEnabledSkillsForUser(ownerId).stream()
                .anyMatch(skill -> Boolean.TRUE.equals(skill.getScriptRequiresApproval()));
    }

    private ToolExecutionResult executeSkillLoad(SkillEntity skill, SkillVersionEntity version) {
        String guide = skillScriptExecutor.loadSkillGuide(skill, version);
        String enrichedGuide = appendSkillPackageManifest(guide, version);
        Map<String, Object> outcome = new LinkedHashMap<>();
        outcome.put("status", "ok");
        outcome.put("skill_id", skill.getId());
        outcome.put("slug", skill.getSlug());
        outcome.put("summary", "已加载技能指南: " + skill.getSlug());
        outcome.put("truncated", false);
        return ToolExecutionResult.ok(enrichedGuide, outcome);
    }

    private ToolExecutionResult executeSkillReadResource(
            SkillEntity skill, SkillVersionEntity version, Map<String, Object> arguments) {
        String path = arguments.get("path") instanceof String value ? value : "";
        try {
            String content = skillScriptExecutor.readSkillResource(skill, version, path);
            Map<String, Object> outcome = new LinkedHashMap<>();
            outcome.put("status", "ok");
            outcome.put("skill_id", skill.getId());
            outcome.put("path", path);
            outcome.put("summary", "已读取技能资源: " + path);
            outcome.put("truncated", false);
            return ToolExecutionResult.ok(content, outcome);
        } catch (DomainException ex) {
            return ToolExecutionResult.error(ex.getCode(), "读取技能资源失败。");
        }
    }

    private ToolExecutionResult executeSkillScript(
            ToolRunView resolvedRun, ToolExecutionContext context, ResolvedSkillCall resolvedCall) {
        String scriptPath = extractTrimmedString(resolvedCall.arguments(), "script_path");
        Map<String, Object> scriptParams = extractObjectMap(resolvedCall.arguments(), "parameters");
        List<String> inputFiles = resolvedRun != null ? resolvedRun.inputFileIds() : List.of();
        try {
            ScriptExecutionOutcome executionOutcome =
                    skillScriptExecutor.executeScript(
                            context.runId(),
                            context.sessionId(),
                            context.toolCallRecordId(),
                            resolvedCall.skill(),
                            resolvedCall.version(),
                            scriptPath,
                            scriptParams,
                            inputFiles,
                            context.ownerId());
            if (!executionOutcome.success()) {
                return ToolExecutionResult.error(
                        executionOutcome.errorCode(),
                        executionOutcome.outputText().isBlank()
                                ? "技能脚本执行失败。"
                                : executionOutcome.outputText());
            }
            List<SavedArtifactInfo> artifacts =
                    executionOutcome.artifacts() != null ? executionOutcome.artifacts() : List.of();
            String outputText =
                    appendSkillArtifactsSummary(executionOutcome.outputText(), artifacts);
            Map<String, Object> outcome = new LinkedHashMap<>();
            outcome.put("status", "ok");
            outcome.put("execution_id", executionOutcome.executionId());
            outcome.put("skill_id", resolvedCall.skill().getId());
            outcome.put("script_path", scriptPath);
            outcome.put("artifacts", artifacts.stream().map(SavedArtifactInfo::toMap).toList());
            outcome.put("summary", "技能脚本执行成功");
            outcome.put("truncated", false);
            return ToolExecutionResult.ok(outputText, outcome);
        } catch (DomainException ex) {
            return ToolExecutionResult.error(ex.getCode(), "技能脚本执行失败。");
        }
    }

    private SkillEntity resolveVisibleSkill(String userId, Map<String, Object> arguments) {
        String slug = extractTrimmedString(arguments, "slug");
        String skillId = extractTrimmedString(arguments, "skill_id");
        return skillService.listEnabledSkillsForUser(userId).stream()
                .filter(skill -> matchesSkillIdentifier(skill, skillId, slug))
                .findFirst()
                .orElse(null);
    }

    private static boolean matchesSkillIdentifier(SkillEntity skill, String skillId, String slug) {
        return (!skillId.isEmpty() && Objects.equals(skill.getId(), skillId))
                || (!slug.isEmpty() && Objects.equals(skill.getSlug(), slug));
    }

    private String appendSkillPackageManifest(String guide, SkillVersionEntity version) {
        if (version == null || version.getManifest() == null) {
            return guide;
        }
        SkillManifest manifest = version.getManifest();
        List<SkillModels.SkillPackageResourceResponse> resources =
                collectNonSkillMdResources(manifest);
        List<SkillModels.SkillScriptResponse> scripts = manifest.scripts();
        if (resources.isEmpty() && scripts.isEmpty()) {
            return guide;
        }
        StringBuilder builder = new StringBuilder(guide != null ? guide : "");
        appendResourcesSection(builder, resources);
        appendScriptsSection(builder, scripts);
        return builder.toString();
    }

    private String appendSkillArtifactsSummary(
            String rawOutput, List<SavedArtifactInfo> artifacts) {
        String safeOutput = rawOutput != null ? rawOutput : "";
        if (artifacts == null || artifacts.isEmpty()) {
            return safeOutput;
        }
        StringBuilder builder = new StringBuilder(safeOutput);
        if (!safeOutput.isEmpty() && !safeOutput.endsWith("\n")) {
            builder.append('\n');
        }
        builder.append("[技能脚本产出文件已保存至会话文件]\n");
        for (SavedArtifactInfo artifact : artifacts) {
            builder.append("- ")
                    .append(artifact.filename())
                    .append(" (file_id=")
                    .append(artifact.fileId())
                    .append(", size_bytes=")
                    .append(artifact.sizeBytes())
                    .append(")\n");
        }
        return builder.toString();
    }

    private SkillParamSummaryResult summarizeSkillScriptParameters(
            Map<String, Object> scriptParams, Map<String, Object> schema) {
        if (scriptParams == null || scriptParams.isEmpty()) {
            return SkillParamSummaryResult.EMPTY;
        }
        Map<?, ?> properties =
                schema != null && schema.get("properties") instanceof Map<?, ?> props
                        ? props
                        : Map.of();
        List<Map<String, Object>> items = new ArrayList<>();
        for (Map.Entry<?, ?> entry : properties.entrySet()) {
            if (!(entry.getKey() instanceof String key) || !scriptParams.containsKey(key)) {
                continue;
            }
            String label = resolveSchemaFieldLabel(entry.getValue(), key);
            String formattedValue = formatSafeSkillParameterValue(scriptParams.get(key));
            items.add(Map.of("name", key, "label", label, "value", formattedValue));
        }
        int hiddenCount = countHiddenKeys(scriptParams, properties);
        return new SkillParamSummaryResult(List.copyOf(items), hiddenCount);
    }

    private List<Map<String, Object>> resolveSafeInputFiles(ToolRunView currentRun) {
        if (currentRun == null || currentRun.inputFileIds().isEmpty()) {
            return List.of();
        }
        List<String> fileIds = new ArrayList<>();
        for (String fileId : currentRun.inputFileIds()) {
            if (fileId != null && !fileId.isBlank()) {
                fileIds.add(fileId);
            }
        }
        if (fileIds.isEmpty()) {
            return List.of();
        }
        Map<String, SessionFileEntity> filesById = new LinkedHashMap<>();
        for (SessionFileEntity file :
                sessionFileMapper.selectByIds(fileIds.stream().distinct().toList())) {
            if (file != null && file.getId() != null) {
                filesById.putIfAbsent(file.getId(), file);
            }
        }
        List<Map<String, Object>> items = new ArrayList<>(fileIds.size());
        for (String fileId : fileIds) {
            items.add(
                    buildSafeInputFileItem(currentRun.sessionId(), fileId, filesById.get(fileId)));
        }
        return List.copyOf(items);
    }

    private Map<String, Object> buildSafeSkillProjection(SkillProjectionSpec spec) {
        SkillParamSummaryResult summary =
                spec.parameterSummary() != null
                        ? spec.parameterSummary()
                        : SkillParamSummaryResult.EMPTY;
        Map<String, Object> projection = new LinkedHashMap<>();
        projection.put("call_id", spec.callId() != null ? spec.callId() : "");
        projection.put("skill_id", spec.skill().getId());
        projection.put("skill_name", resolveSkillDisplayName(spec.skill(), spec.version()));
        projection.put("skill_version_id", spec.version().getId());
        projection.put("skill_version_label", resolveVersionLabel(spec.version()));
        projection.put("script_label", spec.scriptLabel() != null ? spec.scriptLabel() : "");
        projection.put("purpose", spec.purpose() != null ? spec.purpose() : "");
        projection.put("input_files", spec.inputFiles() != null ? spec.inputFiles() : List.of());
        projection.put("parameter_summary", summary.items() != null ? summary.items() : List.of());
        projection.put("hidden_parameter_count", Math.max(0, summary.hiddenCount()));
        projection.put("can_approve", true);
        projection.put("unavailable_reason", null);
        return Collections.unmodifiableMap(projection);
    }

    private List<SkillModels.SkillPackageResourceResponse> collectNonSkillMdResources(
            SkillManifest manifest) {
        List<SkillModels.SkillPackageResourceResponse> resources = new ArrayList<>();
        for (SkillModels.SkillPackageResourceResponse file : manifest.files()) {
            if (file.path() != null && !SKILL_GUIDE_FILENAME.equals(file.path())) {
                resources.add(file);
            }
        }
        return resources;
    }

    private void appendResourcesSection(
            StringBuilder builder, List<SkillModels.SkillPackageResourceResponse> resources) {
        if (resources.isEmpty()) {
            return;
        }
        builder.append("\n\n## 技能包内参考资源\n");
        for (SkillModels.SkillPackageResourceResponse resource : resources) {
            builder.append("- ").append(resource.path());
            if (!resource.text()) {
                builder.append(" [非文本]");
            }
            builder.append('\n');
        }
    }

    private void appendScriptsSection(
            StringBuilder builder, List<SkillModels.SkillScriptResponse> scripts) {
        if (scripts.isEmpty()) {
            return;
        }
        builder.append("\n\n## 技能包可执行脚本与参数 Schema\n");
        builder.append("调用 `skill_execute` 时必须严格按各脚本的 `parameters` JSON Schema 传参（不得臆造或遗漏必填字段）：\n");
        for (SkillModels.SkillScriptResponse script : scripts) {
            appendSingleScriptEntry(builder, script);
        }
    }

    private void appendSingleScriptEntry(
            StringBuilder builder, SkillModels.SkillScriptResponse script) {
        builder.append("- `").append(script.path()).append("`");
        if (script.label() != null && !script.label().isBlank()) {
            builder.append("（").append(script.label().trim()).append("）");
        }
        if (script.purpose() != null && !script.purpose().isBlank()) {
            builder.append("：").append(script.purpose().trim());
        }
        builder.append('\n');
        Map<String, Object> schema = script.parameters();
        if (schema != null && !schema.isEmpty()) {
            try {
                builder.append("  parameters Schema: ")
                        .append(JSON_MAPPER.writeValueAsString(schema))
                        .append('\n');
            } catch (JsonProcessingException ex) {
                log.warn("技能脚本参数 Schema 序列化失败，降级为 Map 文本输出: scriptPath={}", script.path(), ex);
                builder.append("  parameters Schema: ").append(schema).append('\n');
            }
        }
    }

    private Map<String, Object> buildSafeInputFileItem(
            String sessionId, String fileId, SessionFileEntity file) {
        Map<String, Object> item = new LinkedHashMap<>();
        if (file != null && Objects.equals(file.getSessionId(), sessionId)) {
            item.put("file_id", file.getId());
            item.put("filename", file.getFilename());
            item.put("mime_type", file.getMimeType());
            item.put("size_bytes", file.getSizeBytes());
            item.put("available", true);
        } else {
            item.put("file_id", fileId);
            item.put("filename", fileId);
            item.put("mime_type", null);
            item.put("size_bytes", null);
            item.put("available", false);
        }
        return Collections.unmodifiableMap(item);
    }

    private String resolveSchemaFieldLabel(Object propertySchemaObj, String fallbackKey) {
        if (!(propertySchemaObj instanceof Map<?, ?> propertySchema)) {
            return fallbackKey;
        }
        if (propertySchema.get("title") instanceof String title && !title.isBlank()) {
            return title.trim();
        }
        if (propertySchema.get("description") instanceof String description
                && !description.isBlank()) {
            String trimmed = description.trim();
            return trimmed.length() > MAX_PARAM_LABEL_LENGTH
                    ? trimmed.substring(0, MAX_PARAM_LABEL_LENGTH)
                    : trimmed;
        }
        return fallbackKey;
    }

    private String formatSafeSkillParameterValue(Object value) {
        return switch (value) {
            case List<?> list -> "共 " + list.size() + " 项";
            case Map<?, ?> map -> "共 " + map.size() + " 个字段";
            case null, default -> approvalFormatter.formatArgumentValue(value);
        };
    }

    private static String extractTrimmedString(Map<String, Object> arguments, String key) {
        return arguments.get(key) instanceof String value ? value.trim() : "";
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> extractObjectMap(Map<String, Object> arguments, String key) {
        return arguments.get(key) instanceof Map<?, ?> map ? (Map<String, Object>) map : Map.of();
    }

    private static int countHiddenKeys(Map<String, Object> scriptParams, Map<?, ?> properties) {
        int hiddenCount = 0;
        for (String key : scriptParams.keySet()) {
            if (!properties.containsKey(key)) {
                hiddenCount++;
            }
        }
        return hiddenCount;
    }

    private static String resolveSkillDisplayName(SkillEntity skill, SkillVersionEntity version) {
        if (version.getManifest() != null && !version.getManifest().name().isBlank()) {
            return version.getManifest().name().trim();
        }
        return skill.getSlug();
    }

    private static String resolveVersionLabel(SkillVersionEntity version) {
        if (version.getLabel() != null && !version.getLabel().isBlank()) {
            return version.getLabel();
        }
        return "v" + (version.getOrdinal() != null ? version.getOrdinal() : 1);
    }
}
