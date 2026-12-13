package com.athena.tool.runtime;

import com.athena.file.mapper.SessionFileMapper;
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
import com.athena.tool.runtime.SkillToolProjectionSupport.SkillParamSummaryResult;
import com.athena.tool.runtime.ToolArgumentsValidator.ValidationResult;
import com.athena.tool.runtime.ToolExecutionBridge.PreparedToolCall;
import com.athena.tool.runtime.ToolExecutionBridge.ToolExecutionContext;
import com.athena.tool.runtime.ToolExecutionBridge.ToolExecutionResult;
import com.athena.tool.runtime.ToolExecutionBridge.ToolInterceptTarget;
import com.athena.tool.service.ToolApprovalFormatter;
import com.athena.web.DomainException;
import java.util.ArrayList;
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

        private static final Map<String, Object> SCHEMA_SKILL_LOAD = Map.of(
                        "type",
                        "object",
                        "properties",
                        Map.of(
                                        "slug",
                                        Map.of("type", "string", "minLength", 1, "description", "技能 slug")),
                        "required",
                        List.of("slug"),
                        "additionalProperties",
                        false);

        private static final Map<String, Object> SCHEMA_SKILL_READ_RESOURCE = Map.of(
                        "type",
                        "object",
                        "properties",
                        Map.of(
                                        "slug",
                                        Map.of("type", "string", "minLength", 1),
                                        "path",
                                        Map.of("type", "string", "minLength", 1)),
                        "required",
                        List.of("slug", "path"),
                        "additionalProperties",
                        false);

        private static final Map<String, Object> SCHEMA_SKILL_EXECUTE = Map.of(
                        "type",
                        "object",
                        "properties",
                        Map.of(
                                        "slug",
                                        Map.of("type", "string", "minLength", 1),
                                        "script_path",
                                        Map.of("type", "string", "minLength", 1),
                                        "parameters",
                                        Map.of("type", "object")),
                        "required",
                        List.of("slug", "script_path"),
                        "additionalProperties",
                        false);

        private record SkillToolSpec(
                        String toolId,
                        String functionName,
                        Map<String, Object> schema) {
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
        private final ToolArgumentsValidator argumentsValidator;
        private final SkillToolProjectionSupport projectionSupport;

        public SkillToolProvider(
                        SkillService skillService,
                        SkillScriptExecutor skillScriptExecutor,
                        SessionFileMapper sessionFileMapper,
                        ToolApprovalFormatter approvalFormatter,
                        ToolArgumentsValidator argumentsValidator) {
                this.skillService = skillService;
                this.skillScriptExecutor = skillScriptExecutor;
                this.argumentsValidator = argumentsValidator;
                this.projectionSupport = new SkillToolProjectionSupport(sessionFileMapper, approvalFormatter);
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
                StringBuilder skillHint = new StringBuilder("加载已启用技能的操作指南。可用技能: ");
                boolean hasPackage = false;
                boolean hasScripts = false;
                for (int i = 0; i < visibleSkills.size(); i++) {
                        SkillEntity skill = visibleSkills.get(i);
                        if (i > 0) {
                                skillHint.append("；");
                        }
                        SkillVersionEntity ver = skillService.getVersionEntity(skill.getCurrentVersionId());
                        SkillManifest manifest = ver != null ? ver.getManifest() : null;
                        appendSkillHintEntry(skillHint, skill, manifest, selectedSkillIds);
                        if (skill.getFormat() == SkillFormat.PACKAGE) {
                                hasPackage = true;
                                if (manifest != null && !manifest.scripts().isEmpty()) {
                                        hasScripts = true;
                                }
                        }
                }
                return buildSkillDescriptors(skillHint.toString(), hasPackage, hasScripts);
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
                        Set<String> subagentAllowedToolIds) {
                String name = context.toolName().trim();
                SkillToolSpec spec = SPECS_BY_KEY.get(name);
                if (spec == null) {
                        return PreparedToolCall.failed(
                                        null, "builtin", false,
                                        ToolExecutionResult.error("tool_unavailable", "技能工具不可用。"));
                }
                if (isSubagentRun
                                && !ToolProvider.isToolAllowedForSubagent(subagentAllowedToolIds, spec.toolId(),
                                                name)) {
                        return PreparedToolCall.failed(
                                        spec.toolId(),
                                        "builtin",
                                        fallbackSkillApprovalRequired(spec, context.ownerId()),
                                        ToolExecutionResult.error("subagent_tool_forbidden", "子智能体无权调用未授权工具: " + name));
                }
                ValidationResult validation = argumentsValidator.parseAndValidate(context.argumentsJson(),
                                spec.schema());
                if (!validation.valid()) {
                        return PreparedToolCall.failed(
                                        spec.toolId(),
                                        "builtin",
                                        fallbackSkillApprovalRequired(spec, context.ownerId()),
                                        ToolExecutionResult.error("tool_arguments_invalid", validation.errorMessage()));
                }
                return prepareResolvedSkillCall(run, context, name, spec, validation.arguments());
        }

        private PreparedToolCall prepareResolvedSkillCall(
                        ToolRunView run,
                        ToolExecutionContext context,
                        String name,
                        SkillToolSpec spec,
                        Map<String, Object> args) {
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
                Map<String, Object> projection = projectionSupport.buildSafeSkillProjection(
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
                Map<String, Object> projection = projectionSupport.buildSafeSkillProjection(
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
                        ValidationResult scriptValidation = argumentsValidator.validateMap(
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
                SkillParamSummaryResult summaryResult = projectionSupport.summarizeSkillScriptParameters(
                                scriptParams, matchedScript.parameters());
                List<Map<String, Object>> inputFiles = projectionSupport.resolveSafeInputFiles(run);
                Map<String, Object> projection = projectionSupport.buildSafeSkillProjection(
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
                String skillDesc = SkillToolProjectionSupport.truncateHint(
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
                        String skillHint, boolean hasPackage, boolean hasScripts) {
                List<ToolDescriptor> descriptors = new ArrayList<>(3);
                descriptors.add(
                                new ToolDescriptor(
                                                SkillModels.SKILL_LOAD_TOOL_ID,
                                                "skill_load",
                                                ToolProvider.buildFunctionTool("skill_load", skillHint,
                                                                SCHEMA_SKILL_LOAD)));
                if (hasPackage) {
                        descriptors.add(
                                        new ToolDescriptor(
                                                        SkillModels.SKILL_READ_RESOURCE_TOOL_ID,
                                                        "skill_read_resource",
                                                        ToolProvider.buildFunctionTool(
                                                                        "skill_read_resource",
                                                                        "读取技能包内的模板或参考文件",
                                                                        SCHEMA_SKILL_READ_RESOURCE)));
                }
                if (hasScripts) {
                        descriptors.add(
                                        new ToolDescriptor(
                                                        SkillModels.SKILL_EXECUTE_TOOL_ID,
                                                        "skill_execute",
                                                        ToolProvider.buildFunctionTool(
                                                                        "skill_execute",
                                                                        "执行已启用技能包中声明的脚本（支持 Python / Bash / Node.js）",
                                                                        SCHEMA_SKILL_EXECUTE)));
                }
                return descriptors;
        }

        private boolean fallbackSkillApprovalRequired(SkillToolSpec spec, String ownerId) {
                if (!"skill_execute".equals(spec.functionName()) || ownerId == null) {
                        return false;
                }
                return skillService.listEnabledSkillsForUser(ownerId).stream()
                                .anyMatch(s -> Boolean.TRUE.equals(s.getScriptRequiresApproval()));
        }

        private ToolExecutionResult executeSkillLoad(SkillEntity skill, SkillVersionEntity version) {
                String guide = skillScriptExecutor.loadSkillGuide(skill, version);
                String enrichedGuide = projectionSupport.appendSkillPackageManifest(guide, version);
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
                        String outputText = projectionSupport.appendSkillArtifactsSummary(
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
}
