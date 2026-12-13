package com.athena.tool.runtime;

import com.athena.config.JacksonConfig;
import com.athena.file.entity.SessionFileEntity;
import com.athena.file.mapper.SessionFileMapper;
import com.athena.sandbox.SandboxModels.SavedArtifactInfo;
import com.athena.skill.entity.SkillEntity;
import com.athena.skill.entity.SkillVersionEntity;
import com.athena.skill.model.SkillModels;
import com.athena.skill.model.SkillModels.SkillManifest;
import com.athena.tool.service.ToolApprovalFormatter;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * SkillToolProvider 包级协作者：承载技能审批投影、参数摘要、输入文件投影与技能包清单/产物文本拼装。
 */
final class SkillToolProjectionSupport {

    private static final ObjectMapper JSON_MAPPER = JacksonConfig.sharedJsonMapper();

    record SkillParamSummaryResult(List<Map<String, Object>> items, int hiddenCount) {
    }

    private final SessionFileMapper sessionFileMapper;
    private final ToolApprovalFormatter approvalFormatter;

    SkillToolProjectionSupport(
            SessionFileMapper sessionFileMapper, ToolApprovalFormatter approvalFormatter) {
        this.sessionFileMapper = sessionFileMapper;
        this.approvalFormatter = approvalFormatter;
    }

    String appendSkillPackageManifest(String guide, SkillVersionEntity version) {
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

    String appendSkillArtifactsSummary(String rawOutput, List<SavedArtifactInfo> artifacts) {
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

    SkillParamSummaryResult summarizeSkillScriptParameters(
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

    List<Map<String, Object>> resolveSafeInputFiles(ToolRunView currentRun) {
        if (currentRun == null || currentRun.inputFileIds().isEmpty()) {
            return List.of();
        }
        List<Map<String, Object>> items = new ArrayList<>();
        for (String fileId : currentRun.inputFileIds()) {
            if (fileId == null || fileId.isBlank()) {
                continue;
            }
            items.add(buildSafeInputFileItem(currentRun.sessionId(), fileId));
        }
        return List.copyOf(items);
    }

    Map<String, Object> buildSafeSkillProjection(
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

    static String truncateHint(String text, int maxLen) {
        if (text == null) {
            return "";
        }
        String normalized = text.replace('\n', ' ').replace('\r', ' ').trim();
        if (normalized.length() <= maxLen) {
            return normalized;
        }
        return normalized.substring(0, maxLen) + "...";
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

    private Map<String, Object> buildSafeInputFileItem(String sessionId, String fileId) {
        SessionFileEntity file = sessionFileMapper.selectById(fileId);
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
