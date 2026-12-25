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
import com.athena.tool.runtime.ToolExecutionBridge.PreparedToolCall;
import com.athena.tool.runtime.ToolExecutionBridge.ToolExecutionContext;
import com.athena.tool.runtime.ToolExecutionBridge.ToolExecutionResult;
import com.athena.tool.runtime.ToolExecutionBridge.ToolInterceptTarget;
import com.athena.tool.service.ToolApprovalFormatter;
import com.athena.web.DomainException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import org.springframework.stereotype.Component;

/**
 * 技能工具提供者（skill_load / skill_read_resource / skill_execute）。
 */
@Component
public class SkillToolProvider implements ToolProvider {

        private static final ObjectMapper JSON_MAPPER = JacksonConfig.sharedJsonMapper();

        private static final Map<String, Object> SCHEMA_SKILL_LOAD = JsonSchemas.parseObject("""
                        {
                          "type": "object",
                          "properties": {
                            "slug": { "type": "string", "minLength": 1, "description": "技能 slug" }
                          },
                          "required": ["slug"],
                          "additionalProperties": false
                        }
                        """);

        private static final Map<String, Object> SCHEMA_SKILL_READ_RESOURCE = JsonSchemas.parseObject("""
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

        private static final Map<String, Object> SCHEMA_SKILL_EXECUTE = JsonSchemas.parseObject("""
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

        private record SkillToolSpec(
                        String toolId,
                        String functionName,
                        Map<String, Object> schema) {
        }

        private record SkillParamSummaryResult(List<Map<String, Object>> items, int hiddenCount) {
        }

        private static final Map<String, SkillToolSpec> SPECS_BY_KEY;

        static {
                SkillToolSpec loadSpec = new SkillToolSpec(SkillModels.SKILL_LOAD_TOOL_ID, "skill_load",
                                SCHEMA_SKILL_LOAD);
                SkillToolSpec readSpec = new SkillToolSpec(
                                SkillModels.SKILL_READ_RESOURCE_TOOL_ID,
                                "skill_read_resource",
                                SCHEMA_SKILL_READ_RESOURCE);
                SkillToolSpec execSpec = new SkillToolSpec(
                                SkillModels.SKILL_EXECUTE_TOOL_ID, "skill_execute", SCHEMA_SKILL_EXECUTE);
                SPECS_BY_KEY = Map.of(
                                loadSpec.toolId(), loadSpec,
                                loadSpec.functionName(), loadSpec,
                                readSpec.toolId(), readSpec,
                                readSpec.functionName(), readSpec,
                                execSpec.toolId(), execSpec,
                                execSpec.functionName(), execSpec);
        }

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
                return 40;
        }

        @Override
        public List<ToolDescriptor> listTools(ToolRunView run, ToolOptions options) {
                List<SkillEntity> visibleSkills = skillService.listEnabledSkillsForUser(run.ownerId()).stream()
                                .filter(skill -> options.allowsSkill(skill.getId()))
                                .toList();
                if (visibleSkills.isEmpty()) {
                        return List.of();
                }
                Set<String> selectedSkillIds = run.selectedSkillIds();
                List<String> versionIds = new ArrayList<>(visibleSkills.size());
                for (SkillEntity skill : visibleSkills) {
                        if (skill.getCurrentVersionId() != null && !skill.getCurrentVersionId().isBlank()) {
                                versionIds.add(skill.getCurrentVersionId());
                        }
                }
                Map<String, SkillVersionEntity> versionsById = skillService.getVersionEntitiesByIds(versionIds);
                StringBuilder skillHint = new StringBuilder("加载已启用技能的操作指南。可用技能: ");
                boolean hasPackage = false;
                boolean hasScripts = false;
                boolean hasApprovalScripts = false;
                for (int i = 0; i < visibleSkills.size(); i++) {
                        SkillEntity skill = visibleSkills.get(i);
                        if (i > 0) {
                                skillHint.append("；");
                        }
                        String versionId = skill.getCurrentVersionId();
                        SkillVersionEntity ver = versionId != null ? versionsById.get(versionId) : null;
                        SkillManifest manifest = ver != null ? ver.getManifest() : null;
                        appendSkillHintEntry(skillHint, skill, manifest, selectedSkillIds);
                        if (skill.getFormat() == SkillFormat.PACKAGE) {
                                hasPackage = true;
                                if (manifest != null && !manifest.scripts().isEmpty()) {
                                        hasScripts = true;
                                        if (Boolean.TRUE.equals(skill.getScriptRequiresApproval())) {
                                                hasApprovalScripts = true;
                                        }
                                }
                        }
                }
                return buildSkillDescriptors(skillHint.toString(), hasPackage, hasScripts, hasApprovalScripts);
        }

        @Override
        public boolean supports(String toolName) {
                return toolName != null && SPECS_BY_KEY.containsKey(toolName.trim());
        }

        @Override
        public PreparedToolCall prepare(
                        ToolRunView run,
                        ToolExecutionContext context,
                        boolean isSubagentRun,
                        Set<String> subagentAllowedToolIds,
                        boolean enforceRunPolicy) {
                String name = context.toolName().trim();
                SkillToolSpec spec = SPECS_BY_KEY.get(name);
                if (spec == null) {
                        return PreparedToolCall.failed(
                                        null, "builtin", false,
                                        ToolExecutionResult.error("tool_unavailable", "技能工具不可用。"));
                }
                if (enforceRunPolicy
                                && !isSubagentRun
                                && !"skill_execute".equals(spec.functionName())
                                && !hasApprovalRequiredSkill(context.ownerId())) {
                        return ToolProvider.mainAgentForbidden(spec.toolId(), "builtin", false, name);
                }
                if (isSubagentRun && !ToolProvider.isToolAllowedForSubagent(subagentAllowedToolIds, spec.toolId(),
                                name)) {
                        return ToolProvider.subagentForbidden(
                                        spec.toolId(), "builtin",
                                        fallbackSkillApprovalRequired(spec, context.ownerId()), name);
                }
                ValidationOutcome validation = argumentsValidator.parseAndValidate(context.argumentsJson(),
                                spec.schema());
                if (!validation.valid()) {
                        return PreparedToolCall.failed(
                                        spec.toolId(),
                                        "builtin",
                                        fallbackSkillApprovalRequired(spec, context.ownerId()),
                                        ToolExecutionResult.error("tool_arguments_invalid", validation.errorMessage()));
                }
                return prepareResolvedSkillCall(
                                run,
                                context,
                                name,
                                spec,
                                validation.arguments(),
                                enforceRunPolicy && !isSubagentRun);
        }

        private PreparedToolCall prepareResolvedSkillCall(
                        ToolRunView run,
                        ToolExecutionContext context,
                        String name,
                        SkillToolSpec spec,
                        Map<String, Object> args,
                        boolean mainAgentRestricted) {
                SkillEntity skill = resolveVisibleSkill(context.ownerId(), args);
                if (skill == null || !context.options().allowsSkill(skill.getId())) {
                        return PreparedToolCall.failed(
                                        spec.toolId(),
                                        "builtin",
                                        fallbackSkillApprovalRequired(spec, context.ownerId()),
                                        ToolExecutionResult.error("skill_not_found", "未找到可用的技能。"));
                }
                boolean skillApproval = "skill_execute".equals(spec.functionName())
                                && Boolean.TRUE.equals(skill.getScriptRequiresApproval());
                if (mainAgentRestricted && "skill_execute".equals(spec.functionName()) && !skillApproval) {
                        return ToolProvider.mainAgentForbidden(spec.toolId(), "builtin", false, name);
                }
                SkillVersionEntity version = skillService.getVersionEntity(skill.getCurrentVersionId());
                if (version == null) {
                        return PreparedToolCall.failed(
                                        spec.toolId(),
                                        "builtin",
                                        skillApproval,
                                        ToolExecutionResult.error("skill_not_found", "未找到可用的技能。"));
                }
                if ("skill_load".equals(spec.functionName())) {
                        return prepareSkillLoad(context, name, spec, skill, version, args);
                }
                if ("skill_read_resource".equals(spec.functionName())) {
                        return prepareSkillReadResource(context, name, spec, skill, version, args);
                }
                return prepareSkillExecute(run, context, name, spec, skill, version, skillApproval, args);
        }

        private PreparedToolCall prepareSkillLoad(
                        ToolExecutionContext context,
                        String name,
                        SkillToolSpec spec,
                        SkillEntity skill,
                        SkillVersionEntity version,
                        Map<String, Object> args) {
                List<Map<String, Object>> paramSummary = List.of(
                                Map.of("name", "slug", "label", "技能标识", "value", skill.getSlug()));
                Map<String, Object> projection = buildSafeSkillProjection(
                                context.protocolToolCallId(),
                                skill,
                                version,
                                "技能操作指南",
                                "加载已启用技能的操作指南",
                                List.of(),
                                paramSummary,
                                0);
                return PreparedToolCall.ready(
                                name,
                                spec.toolId(),
                                "builtin",
                                false,
                                false,
                                ToolInterceptTarget.BUILTIN,
                                args,
                                projection,
                                (execCtx, remainingTimeout) -> executeSkillLoad(skill, version));
        }

        private PreparedToolCall prepareSkillReadResource(
                        ToolExecutionContext context,
                        String name,
                        SkillToolSpec spec,
                        SkillEntity skill,
                        SkillVersionEntity version,
                        Map<String, Object> args) {
                String path = args.get("path") instanceof String s ? s.trim() : "";
                List<Map<String, Object>> paramSummary = List.of(
                                Map.of("name", "slug", "label", "技能标识", "value", skill.getSlug()),
                                Map.of("name", "path", "label", "资源路径", "value", path));
                Map<String, Object> projection = buildSafeSkillProjection(
                                context.protocolToolCallId(),
                                skill,
                                version,
                                path.isBlank() ? "技能资源" : path,
                                "读取技能包参考资源文件",
                                List.of(),
                                paramSummary,
                                0);
                return PreparedToolCall.ready(
                                name,
                                spec.toolId(),
                                "builtin",
                                false,
                                false,
                                ToolInterceptTarget.BUILTIN,
                                args,
                                projection,
                                (execCtx, remainingTimeout) -> executeSkillReadResource(skill, version, args));
        }

        @SuppressWarnings("unchecked")
        private PreparedToolCall prepareSkillExecute(
                        ToolRunView run,
                        ToolExecutionContext context,
                        String name,
                        SkillToolSpec spec,
                        SkillEntity skill,
                        SkillVersionEntity version,
                        boolean skillApproval,
                        Map<String, Object> args) {
                String scriptPath = args.get("script_path") instanceof String s ? s.trim() : "";
                SkillModels.SkillScriptResponse matchedScript = findDeclaredScript(version, scriptPath);
                if (matchedScript == null) {
                        return buildMissingScriptFailure(spec.toolId(), skillApproval, scriptPath);
                }
                Map<String, Object> scriptParams = args.get("parameters") instanceof Map<?, ?> m
                                ? (Map<String, Object>) m
                                : Map.of();
                if (matchedScript.parameters() != null && !matchedScript.parameters().isEmpty()) {
                        ValidationOutcome scriptValidation = argumentsValidator.validateMap(
                                        scriptParams, matchedScript.parameters(), "parameters");
                        if (!scriptValidation.valid()) {
                                return PreparedToolCall.failed(
                                                spec.toolId(),
                                                "builtin",
                                                skillApproval,
                                                ToolExecutionResult.error(
                                                                "tool_arguments_invalid",
                                                                scriptValidation.errorMessage()));
                        }
                }
                SkillParamSummaryResult summaryResult = summarizeSkillScriptParameters(
                                scriptParams, matchedScript.parameters());
                List<Map<String, Object>> inputFiles = resolveSafeInputFiles(run);
                Map<String, Object> projection = buildSafeSkillProjection(
                                context.protocolToolCallId(),
                                skill,
                                version,
                                matchedScript.label(),
                                matchedScript.purpose(),
                                inputFiles,
                                summaryResult.items(),
                                summaryResult.hiddenCount());
                return PreparedToolCall.ready(
                                name,
                                spec.toolId(),
                                "builtin",
                                skillApproval,
                                false,
                                ToolInterceptTarget.BUILTIN,
                                args,
                                projection,
                                (execCtx, remainingTimeout) -> executeSkillScript(run, execCtx, skill, version, args));
        }

        private static SkillModels.SkillScriptResponse findDeclaredScript(
                        SkillVersionEntity version, String scriptPath) {
                List<SkillModels.SkillScriptResponse> versionScripts = version.getManifest() != null
                                ? version.getManifest().scripts()
                                : List.of();
                return versionScripts.stream()
                                .filter(s -> scriptPath.equals(s.path()))
                                .findFirst()
                                .orElse(null);
        }

        private static PreparedToolCall buildMissingScriptFailure(
                        String toolId, boolean skillApproval, String scriptPath) {
                if (!SandboxModels.isSupportedScriptPath(scriptPath)) {
                        return PreparedToolCall.failed(
                                        toolId,
                                        "builtin",
                                        skillApproval,
                                        ToolExecutionResult.error("skill_script_path_invalid", "技能脚本路径不合法。"));
                }
                return PreparedToolCall.failed(
                                toolId,
                                "builtin",
                                skillApproval,
                                ToolExecutionResult.error("skill_script_not_found", "未找到已声明的技能脚本。"));
        }

        private static void appendSkillHintEntry(
                        StringBuilder skillHint,
                        SkillEntity skill,
                        SkillManifest manifest,
                        Set<String> selectedSkillIds) {
                String skillName = manifest != null && !manifest.name().isBlank()
                                ? manifest.name().trim()
                                : skill.getSlug();
                String skillDesc = ToolProvider.truncateHint(
                                manifest != null ? manifest.description().trim() : "", 80);
                skillHint.append(skill.getSlug()).append("（").append(skillName);
                if (!skillDesc.isBlank()) {
                        skillHint.append("：").append(skillDesc);
                }
                skillHint.append("）");
                if (selectedSkillIds.contains(skill.getId())) {
                        skillHint.append("[项目默认/已选]");
                }
        }

        private static List<ToolDescriptor> buildSkillDescriptors(
                        String skillHint, boolean hasPackage, boolean hasScripts, boolean hasApprovalScripts) {
                List<ToolDescriptor> descriptors = new ArrayList<>(3);
                descriptors.add(
                                new ToolDescriptor(
                                                SkillModels.SKILL_LOAD_TOOL_ID,
                                                "skill_load",
                                                new LlmToolDefinition("skill_load", skillHint,
                                                                SCHEMA_SKILL_LOAD),
                                                false,
                                                hasApprovalScripts));
                if (hasPackage) {
                        descriptors.add(
                                        new ToolDescriptor(
                                                        SkillModels.SKILL_READ_RESOURCE_TOOL_ID,
                                                        "skill_read_resource",
                                                        new LlmToolDefinition(
                                                                        "skill_read_resource",
                                                                        "读取技能包内的模板或参考文件",
                                                                        SCHEMA_SKILL_READ_RESOURCE),
                                                        false,
                                                        hasApprovalScripts));
                }
                if (hasScripts) {
                        descriptors.add(
                                        new ToolDescriptor(
                                                        SkillModels.SKILL_EXECUTE_TOOL_ID,
                                                        "skill_execute",
                                                        new LlmToolDefinition(
                                                                        "skill_execute",
                                                                        "执行已启用技能包中声明的脚本（支持 Python / Bash / Node.js）",
                                                                        SCHEMA_SKILL_EXECUTE),
                                                        hasApprovalScripts,
                                                        false));
                }
                return descriptors;
        }

        private boolean fallbackSkillApprovalRequired(SkillToolSpec spec, String ownerId) {
                if (!"skill_execute".equals(spec.functionName()) || ownerId == null) {
                        return false;
                }
                return hasApprovalRequiredSkill(ownerId);
        }

        private boolean hasApprovalRequiredSkill(String ownerId) {
                if (ownerId == null) {
                        return false;
                }
                return skillService.listEnabledSkillsForUser(ownerId).stream()
                                .anyMatch(s -> Boolean.TRUE.equals(s.getScriptRequiresApproval()));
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
                        SkillEntity skill, SkillVersionEntity version, Map<String, Object> args) {
                String path = args.get("path") instanceof String s ? s : "";
                try {
                        String content = skillScriptExecutor.readSkillResource(skill, version, path);
                        Map<String, Object> outcome = new LinkedHashMap<>();
                        outcome.put("status", "ok");
                        outcome.put("skill_id", skill.getId());
                        outcome.put("path", path);
                        outcome.put("summary", "已读取技能资源: " + path);
                        outcome.put("truncated", false);
                        return ToolExecutionResult.ok(content, outcome);
                } catch (DomainException e) {
                        return ToolExecutionResult.error(e.getCode(), "读取技能资源失败。");
                }
        }

        @SuppressWarnings({ "unchecked", "null" })
        private ToolExecutionResult executeSkillScript(
                        ToolRunView resolvedRun,
                        ToolExecutionContext context,
                        SkillEntity skill,
                        SkillVersionEntity version,
                        Map<String, Object> args) {
                String scriptPath = args.get("script_path") instanceof String s ? s.trim() : "";
                Map<String, Object> params = args.get("parameters") instanceof Map<?, ?> m
                                ? (Map<String, Object>) m
                                : Map.of();
                List<String> inputFiles = resolvedRun != null ? resolvedRun.inputFileIds() : List.of();
                try {
                        ScriptExecutionOutcome execOutcome = skillScriptExecutor.executeScript(
                                        context.runId(),
                                        context.sessionId(),
                                        context.toolCallRecordId(),
                                        skill,
                                        version,
                                        scriptPath,
                                        params,
                                        inputFiles,
                                        context.ownerId());
                        if (!execOutcome.success()) {
                                return ToolExecutionResult.error(
                                                execOutcome.errorCode(),
                                                execOutcome.outputText().isBlank()
                                                                ? "技能脚本执行失败。"
                                                                : execOutcome.outputText());
                        }
                        List<SavedArtifactInfo> artifacts = execOutcome.artifacts() != null
                                        ? execOutcome.artifacts()
                                        : List.of();
                        String outputText = appendSkillArtifactsSummary(
                                        execOutcome.outputText(), artifacts);
                        Map<String, Object> outcome = new LinkedHashMap<>();
                        outcome.put("status", "ok");
                        outcome.put("execution_id", execOutcome.executionId());
                        outcome.put("skill_id", skill.getId());
                        outcome.put("script_path", scriptPath);
                        outcome.put("artifacts", artifacts.stream().map(SavedArtifactInfo::toMap).toList());
                        outcome.put("summary", "技能脚本执行成功");
                        outcome.put("truncated", false);
                        return ToolExecutionResult.ok(outputText, outcome);
                } catch (DomainException e) {
                        return ToolExecutionResult.error(e.getCode(), "技能脚本执行失败。");
                }
        }

        private SkillEntity resolveVisibleSkill(String userId, Map<String, Object> args) {
                String slug = args.get("slug") instanceof String s ? s.trim() : "";
                String skillId = args.get("skill_id") instanceof String s ? s.trim() : "";
                return skillService.listEnabledSkillsForUser(userId).stream()
                                .filter(
                                                s -> (!skillId.isEmpty() && Objects.equals(s.getId(), skillId))
                                                                || (!slug.isEmpty()
                                                                                && Objects.equals(s.getSlug(), slug)))
                                .findFirst()
                                .orElse(null);
        }

        private String appendSkillPackageManifest(String guide, SkillVersionEntity version) {
                if (version == null || version.getManifest() == null) {
                        return guide;
                }
                SkillManifest manifest = version.getManifest();
                List<SkillModels.SkillPackageResourceResponse> resources = collectNonSkillMdResources(manifest);
                List<SkillModels.SkillScriptResponse> scripts = manifest.scripts();
                if (resources.isEmpty() && scripts.isEmpty()) {
                        return guide;
                }
                StringBuilder sb = new StringBuilder(guide != null ? guide : "");
                appendResourcesSection(sb, resources);
                appendScriptsSection(sb, scripts);
                return sb.toString();
        }

        private String appendSkillArtifactsSummary(String rawOutput, List<SavedArtifactInfo> artifacts) {
                String safe = rawOutput != null ? rawOutput : "";
                if (artifacts == null || artifacts.isEmpty()) {
                        return safe;
                }
                StringBuilder sb = new StringBuilder(safe);
                if (!safe.isEmpty() && !safe.endsWith("\n")) {
                        sb.append('\n');
                }
                sb.append("[技能脚本产出文件已保存至会话文件]\n");
                for (SavedArtifactInfo art : artifacts) {
                        sb.append("- ")
                                        .append(art.filename())
                                        .append(" (file_id=")
                                        .append(art.fileId())
                                        .append(", size_bytes=")
                                        .append(art.sizeBytes())
                                        .append(")\n");
                }
                return sb.toString();
        }

        private SkillParamSummaryResult summarizeSkillScriptParameters(
                        Map<String, Object> scriptParams, Map<String, Object> schema) {
                if (scriptParams == null || scriptParams.isEmpty()) {
                        return new SkillParamSummaryResult(List.of(), 0);
                }
                Map<?, ?> props = schema != null && schema.get("properties") instanceof Map<?, ?> p
                                ? p
                                : Map.of();
                List<Map<String, Object>> items = new ArrayList<>();
                for (Map.Entry<?, ?> entry : props.entrySet()) {
                        if (!(entry.getKey() instanceof String key) || !scriptParams.containsKey(key)) {
                                continue;
                        }
                        String label = resolveSchemaFieldLabel(entry.getValue(), key);
                        String formattedValue = formatSafeSkillParameterValue(scriptParams.get(key));
                        items.add(Map.of("name", key, "label", label, "value", formattedValue));
                }
                int hiddenCount = countHiddenKeys(scriptParams, props);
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
                for (SessionFileEntity file : sessionFileMapper.selectByIds(fileIds.stream().distinct().toList())) {
                        if (file != null && file.getId() != null) {
                                filesById.putIfAbsent(file.getId(), file);
                        }
                }
                List<Map<String, Object>> items = new ArrayList<>(fileIds.size());
                for (String fileId : fileIds) {
                        items.add(buildSafeInputFileItem(currentRun.sessionId(), fileId, filesById.get(fileId)));
                }
                return List.copyOf(items);
        }

        private Map<String, Object> buildSafeSkillProjection(
                        String callId,
                        SkillEntity skill,
                        SkillVersionEntity version,
                        String scriptLabel,
                        String purpose,
                        List<Map<String, Object>> inputFiles,
                        List<Map<String, Object>> parameterSummary,
                        int hiddenParameterCount) {
                String skillName = resolveSkillDisplayName(skill, version);
                String versionLabel = resolveVersionLabel(version);

                Map<String, Object> projection = new LinkedHashMap<>();
                projection.put("call_id", callId != null ? callId : "");
                projection.put("skill_id", skill.getId());
                projection.put("skill_name", skillName);
                projection.put("skill_version_id", version.getId());
                projection.put("skill_version_label", versionLabel);
                projection.put("script_label", scriptLabel != null ? scriptLabel : "");
                projection.put("purpose", purpose != null ? purpose : "");
                projection.put("input_files", inputFiles != null ? inputFiles : List.of());
                projection.put("parameter_summary", parameterSummary != null ? parameterSummary : List.of());
                projection.put("hidden_parameter_count", Math.max(0, hiddenParameterCount));
                projection.put("can_approve", true);
                projection.put("unavailable_reason", null);
                return Collections.unmodifiableMap(projection);
        }

        private List<SkillModels.SkillPackageResourceResponse> collectNonSkillMdResources(
                        SkillManifest manifest) {
                List<SkillModels.SkillPackageResourceResponse> resources = new ArrayList<>();
                for (SkillModels.SkillPackageResourceResponse f : manifest.files()) {
                        if (f.path() != null && !"SKILL.md".equals(f.path())) {
                                resources.add(f);
                        }
                }
                return resources;
        }

        private void appendResourcesSection(
                        StringBuilder sb, List<SkillModels.SkillPackageResourceResponse> resources) {
                if (resources.isEmpty()) {
                        return;
                }
                sb.append("\n\n## 技能包内参考资源\n");
                for (SkillModels.SkillPackageResourceResponse r : resources) {
                        sb.append("- ").append(r.path());
                        if (!r.text()) {
                                sb.append(" [非文本]");
                        }
                        sb.append('\n');
                }
        }

        private void appendScriptsSection(
                        StringBuilder sb, List<SkillModels.SkillScriptResponse> scripts) {
                if (scripts.isEmpty()) {
                        return;
                }
                sb.append("\n\n## 技能包可执行脚本与参数 Schema\n");
                sb.append("调用 `skill_execute` 时必须严格按各脚本的 `parameters` JSON Schema 传参（不得臆造或遗漏必填字段）：\n");
                for (SkillModels.SkillScriptResponse s : scripts) {
                        appendSingleScriptEntry(sb, s);
                }
        }

        private void appendSingleScriptEntry(StringBuilder sb, SkillModels.SkillScriptResponse s) {
                sb.append("- `").append(s.path()).append("`");
                if (s.label() != null && !s.label().isBlank()) {
                        sb.append("（").append(s.label().trim()).append("）");
                }
                if (s.purpose() != null && !s.purpose().isBlank()) {
                        sb.append("：").append(s.purpose().trim());
                }
                sb.append('\n');
                Map<String, Object> schema = s.parameters();
                if (schema != null && !schema.isEmpty()) {
                        try {
                                sb.append("  parameters Schema: ")
                                                .append(JSON_MAPPER.writeValueAsString(schema))
                                                .append('\n');
                        } catch (Exception ignored) {
                                sb.append("  parameters Schema: ").append(schema).append('\n');
                        }
                }
        }

        private Map<String, Object> buildSafeInputFileItem(String sessionId, String fileId, SessionFileEntity file) {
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

        private String resolveSchemaFieldLabel(Object propSchemaObj, String fallbackKey) {
                if (!(propSchemaObj instanceof Map<?, ?> propSchema)) {
                        return fallbackKey;
                }
                if (propSchema.get("title") instanceof String title && !title.isBlank()) {
                        return title.trim();
                }
                if (propSchema.get("description") instanceof String desc && !desc.isBlank()) {
                        String trimmed = desc.trim();
                        return trimmed.length() > 60 ? trimmed.substring(0, 60) : trimmed;
                }
                return fallbackKey;
        }

        private String formatSafeSkillParameterValue(Object value) {
                if (value instanceof List<?> list) {
                        return "共 " + list.size() + " 项";
                }
                if (value instanceof Map<?, ?> map) {
                        return "共 " + map.size() + " 个字段";
                }
                return approvalFormatter.formatArgumentValue(value);
        }

        private static int countHiddenKeys(Map<String, Object> scriptParams, Map<?, ?> props) {
                int hiddenCount = 0;
                for (String key : scriptParams.keySet()) {
                        if (!props.containsKey(key)) {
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
