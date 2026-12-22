package com.athena.run.worker.compression;

import com.athena.common.CommonUtils;
import com.athena.config.JacksonConfig;
import com.athena.file.model.FileModels.SessionFileResponse;
import com.athena.file.service.SessionFileService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 工具输出入口预处理组件：负责通用 PII 确定性脱敏、结构感知安全截断（JSON / 表格 / 日志 / 普通文本）
 * 以及沙箱启用时的结构化列表只读文件外置落盘。
 */
public final class ToolOutputIngressSupport {

    private static final Logger log = LoggerFactory.getLogger(ToolOutputIngressSupport.class);
    private static final ObjectMapper JSON_MAPPER = JacksonConfig.sharedJsonMapper();

    private static final List<String> PRIMARY_KEY_CANDIDATES = List.of("candidate_id", "requisition_id", "interview_id",
            "offer_id", "id");
    private static final List<String> WRAPPER_ARRAY_FIELDS = List.of("items", "candidates", "data", "results",
            "records", "rows", "list");
    private static final Set<String> OBJECT_STATUS_KEYS = Set.of(
            "status", "state", "code", "error", "error_code", "message", "ok", "success", "total", "count");
    private static final int MAX_OMITTED_KEY_COUNT = 30;
    private static final int MAX_OMITTED_KEYS_CHARS = 300;
    private static final String HARD_CAP_SUFFIX = "\n...[已截断]";

    private static final Pattern ID_CARD_PATTERN = Pattern.compile(
            "(?<![0-9A-Za-z])([1-9]\\d{5})((?:19|20)\\d{2}(?:0[1-9]|1[0-2])(?:0[1-9]|[12]\\d|3[01]))(\\d{3}[\\dXx])(?![0-9A-Za-z])");
    private static final Pattern BANK_CARD_PATTERN = Pattern.compile(
            "(?<!\\d)(\\d{4})(\\d{5,11})(\\d{4})(?!\\d)");
    private static final Pattern MOBILE_PATTERN = Pattern.compile(
            "(?<!\\d)(1[3-9]\\d)(\\d{4})(\\d{4})(?!\\d)");
    private static final Pattern EMAIL_PATTERN = Pattern.compile(
            "(?<![A-Za-z0-9._%+-])([A-Za-z0-9._%+-])([A-Za-z0-9._%+-]*)(@[A-Za-z0-9.-]+\\.[A-Za-z]{2,})(?![A-Za-z0-9.-])");
    private static final Pattern LOG_ERROR_PATTERN = Pattern.compile(
            "(ERROR|Exception|Traceback|Caused by)", Pattern.CASE_INSENSITIVE);
    private static final Pattern MD_SEPARATOR_PATTERN = Pattern.compile(
            "^\\s*\\|?\\s*:?-{3,}:?\\s*(\\|\\s*:?-{3,}:?\\s*)+\\|?\\s*$");

    private ToolOutputIngressSupport() {
    }

    public record OffloadResult(String fileId, String filename, List<String> columns, int rowCount) {
        public static OffloadResult empty() {
            return new OffloadResult(null, null, List.of(), 0);
        }

        public boolean isPresent() {
            return !CommonUtils.isBlank(fileId) && !CommonUtils.isBlank(filename);
        }
    }

    public record IngestResult(String content, OffloadResult offload) {
    }

    private record ParsedOutput(
            String trimmed,
            JsonNode json,
            List<String> nonEmptyLines,
            String[] allLines) {
    }

    public static String maskPii(String raw, boolean enabled) {
        if (!enabled || raw == null || raw.isEmpty()) {
            return raw == null ? "" : raw;
        }
        String masked = maskPattern(raw, ID_CARD_PATTERN, "********");
        masked = maskPattern(masked, BANK_CARD_PATTERN, "****");
        masked = maskPattern(masked, MOBILE_PATTERN, "****");
        return maskPattern(masked, EMAIL_PATTERN, "***");
    }

    public static String truncateForContext(String toolCallId, String rawOutput, int maxChars, boolean hasRecallTool) {
        return truncateForContext(toolCallId, rawOutput, maxChars, hasRecallTool, null);
    }

    public static String truncateForContext(
            String toolCallId, String rawOutput, int maxChars, boolean hasRecallTool, OffloadResult offloadResult) {
        if (rawOutput == null || rawOutput.isEmpty()) {
            return "";
        }
        int effectiveMax = Math.max(200, maxChars);
        if (rawOutput.length() <= effectiveMax) {
            return rawOutput;
        }
        ParsedOutput parsed = parseOutput(rawOutput);
        String out = truncateParsed(
                toolCallId, rawOutput, parsed, effectiveMax, hasRecallTool, offloadResult);
        return capTotalLength(out, effectiveMax);
    }

    public static IngestResult ingestForContext(
            SessionFileService fileService,
            String sessionId,
            String ownerId,
            String offloadFileToken,
            String toolCallId,
            String rawOutput,
            int maxChars,
            boolean hasRecallTool,
            boolean sandboxEnabled) {
        if (rawOutput == null || rawOutput.isEmpty()) {
            return new IngestResult("", OffloadResult.empty());
        }
        int effectiveMax = Math.max(200, maxChars);
        if (rawOutput.length() <= effectiveMax) {
            return new IngestResult(rawOutput, OffloadResult.empty());
        }
        ParsedOutput parsed = parseOutput(rawOutput);
        OffloadResult offload = tryOffloadParsed(
                fileService, sessionId, ownerId, offloadFileToken, rawOutput,
                maxChars, sandboxEnabled, parsed);
        String truncated = truncateParsed(
                toolCallId, rawOutput, parsed, effectiveMax, hasRecallTool, offload);
        return new IngestResult(capTotalLength(truncated, effectiveMax), offload);
    }

    private static String capTotalLength(String text, int maxChars) {
        if (text == null || text.length() <= maxChars) {
            return text;
        }
        int keep = Math.max(0, maxChars - HARD_CAP_SUFFIX.length());
        return safePrefix(text, keep) + HARD_CAP_SUFFIX;
    }

    private static String assembleWithFooter(String body, String footer, int maxChars) {
        if (footer == null || footer.isEmpty()) {
            return capTotalLength(body, maxChars);
        }
        if (body.length() + footer.length() <= maxChars) {
            return body + footer;
        }
        int bodyCap = maxChars - footer.length() - HARD_CAP_SUFFIX.length() - 1;
        if (bodyCap > 0) {
            return safePrefix(body, bodyCap) + HARD_CAP_SUFFIX + "\n" + footer;
        }
        return capTotalLength(body + footer, maxChars);
    }

    public static OffloadResult tryOffloadStructuredList(
            SessionFileService fileService, String sessionId, String ownerId,
            String toolCallId, String rawOutput, int maxChars, boolean sandboxEnabled) {
        if (!canOffload(fileService, sessionId, ownerId, toolCallId, rawOutput, maxChars, sandboxEnabled)) {
            return OffloadResult.empty();
        }
        return tryOffloadParsed(
                fileService, sessionId, ownerId, toolCallId, rawOutput,
                maxChars, sandboxEnabled, parseOutput(rawOutput));
    }

    private static OffloadResult tryOffloadParsed(
            SessionFileService fileService,
            String sessionId,
            String ownerId,
            String toolCallId,
            String rawOutput,
            int maxChars,
            boolean sandboxEnabled,
            ParsedOutput parsed) {
        if (!canOffload(fileService, sessionId, ownerId, toolCallId, rawOutput, maxChars, sandboxEnabled)) {
            return OffloadResult.empty();
        }
        StructuredListMeta meta = detectStructuredList(parsed);
        if (meta == null) {
            return OffloadResult.empty();
        }
        String filename = "tool_output_" + sanitizeFileToken(toolCallId) + "." + meta.extension();
        try {
            SessionFileResponse saved = fileService.saveArtifact(
                    sessionId, ownerId, toolCallId, 0, filename, rawOutput.getBytes(StandardCharsets.UTF_8));
            return new OffloadResult(saved.id(), saved.filename(), meta.columns(), meta.rowCount());
        } catch (RuntimeException ex) {
            log.warn("沙箱外置工具输出文件失败，回退仅保留截断摘要: sessionId={}, toolCallId={}, err={}",
                    sessionId, toolCallId, ex.getMessage());
            return OffloadResult.empty();
        }
    }

    private static ParsedOutput parseOutput(String rawOutput) {
        String trimmed = rawOutput.strip();
        JsonNode json = parseJsonOrNull(trimmed);
        if (json != null) {
            return new ParsedOutput(trimmed, json, List.of(), new String[0]);
        }
        String[] allLines = rawOutput.split("\\R", -1);
        List<String> nonEmpty = Arrays.stream(allLines)
                .filter(line -> !line.isBlank())
                .toList();
        return new ParsedOutput(trimmed, null, nonEmpty, allLines);
    }

    private static String truncateParsed(
            String toolCallId,
            String rawOutput,
            ParsedOutput parsed,
            int maxChars,
            boolean hasRecallTool,
            OffloadResult offload) {
        String out = tryTruncateJson(toolCallId, parsed, maxChars, hasRecallTool, offload);
        if (out == null) {
            out = tryTruncateTable(toolCallId, rawOutput, parsed, maxChars, hasRecallTool, offload);
        }
        if (out == null) {
            out = isLogOrStackTrace(rawOutput)
                    ? truncateLogOutput(
                            toolCallId, parsed.allLines(), rawOutput.length(), maxChars, hasRecallTool)
                    : truncatePlainText(toolCallId, rawOutput, maxChars, hasRecallTool, offload);
        }
        return out;
    }

    public static String safePrefix(String text, int maxChars) {
        if (text == null || maxChars <= 0) {
            return "";
        }
        if (text.length() <= maxChars) {
            return text;
        }
        int end = Character.isHighSurrogate(text.charAt(maxChars - 1)) ? maxChars - 1 : maxChars;
        return text.substring(0, Math.max(0, end));
    }

    public static String safeSuffix(String text, int maxChars) {
        if (text == null || maxChars <= 0) {
            return "";
        }
        if (text.length() <= maxChars) {
            return text;
        }
        int start = text.length() - maxChars;
        if (Character.isLowSurrogate(text.charAt(start))) {
            start++;
        }
        return text.substring(Math.min(start, text.length()));
    }

    private static boolean canOffload(
            SessionFileService fileService, String sessionId, String ownerId,
            String toolCallId, String rawOutput, int maxChars, boolean sandboxEnabled) {
        return sandboxEnabled && fileService != null
                && !CommonUtils.isBlank(sessionId) && !CommonUtils.isBlank(ownerId) && !CommonUtils.isBlank(toolCallId)
                && rawOutput != null && rawOutput.length() > Math.max(200, maxChars);
    }

    private static String sanitizeFileToken(String raw) {
        String safe = raw.replaceAll("[^A-Za-z0-9_-]", "_");
        return safe.length() > 48 ? safe.substring(0, 48) : safe;
    }

    private static String tryTruncateJson(
            String toolCallId,
            ParsedOutput parsed,
            int maxChars,
            boolean hasRecallTool,
            OffloadResult offload) {
        JsonNode root = parsed.json();
        if (root == null) {
            return null;
        }
        int trimmedLength = parsed.trimmed().length();
        if (root.isArray()) {
            return formatTruncatedJsonArray(
                    toolCallId, root, null, Map.of(), Map.of(), trimmedLength, maxChars, hasRecallTool, offload);
        }
        return root.isObject()
                ? formatTruncatedJsonObject(
                        toolCallId, root, trimmedLength, maxChars, hasRecallTool, offload)
                : null;
    }

    static JsonNode parseJsonOrNull(String trimmed) {
        if (!(trimmed.startsWith("[") || trimmed.startsWith("{"))) {
            return null;
        }
        try {
            return JSON_MAPPER.readTree(trimmed);
        } catch (Exception e) {
            return null;
        }
    }

    private static String formatTruncatedJsonObject(
            String toolCallId, JsonNode obj, int totalChars, int maxChars,
            boolean hasRecallTool, OffloadResult offload) {
        Map<String, String> statusSummary = new LinkedHashMap<>();
        Map<String, Integer> arrayCounts = new LinkedHashMap<>();
        List<String> topKeys = new ArrayList<>();
        PrimaryArrayHit arrayHit = inspectJsonObject(obj, topKeys, statusSummary, arrayCounts);
        if (arrayHit != null && arrayHit.array().size() >= 2) {
            return formatTruncatedJsonArray(
                    toolCallId, arrayHit.array(), arrayHit.fieldName(), statusSummary, arrayCounts,
                    totalChars, maxChars, hasRecallTool, offload);
        }
        StringBuilder sb = new StringBuilder("[JSON 对象已截断 | 原长度=").append(totalChars)
                .append(" 字符 | 顶层键=").append(String.join(", ", topKeys)).append("]\n");
        if (!statusSummary.isEmpty()) {
            sb.append("关键状态字段: ").append(statusSummary).append("\n");
        }
        if (!arrayCounts.isEmpty()) {
            sb.append("各数组字段条数: ").append(arrayCounts).append("\n");
        }
        String footer = buildFooter(toolCallId, hasRecallTool, offload, false);
        int previewBudget = Math.max(120, maxChars - sb.length() - footer.length() - 16);
        return assembleWithFooter(sb.append(safePrefix(obj.toString(), previewBudget)).append("\n").toString(), footer,
                maxChars);
    }

    private static PrimaryArrayHit inspectJsonObject(
            JsonNode obj, List<String> topKeys, Map<String, String> statusSummary) {
        return inspectJsonObject(obj, topKeys, statusSummary, null);
    }

    private static PrimaryArrayHit inspectJsonObject(
            JsonNode obj,
            List<String> topKeys,
            Map<String, String> statusSummary,
            Map<String, Integer> arrayCounts) {
        PrimaryArrayHit best = null;
        Iterator<Map.Entry<String, JsonNode>> fields = obj.fields();
        while (fields.hasNext()) {
            Map.Entry<String, JsonNode> entry = fields.next();
            String key = entry.getKey();
            JsonNode val = entry.getValue();
            topKeys.add(key);
            if (val != null && val.isValueNode() && OBJECT_STATUS_KEYS.contains(key.toLowerCase(Locale.ROOT))) {
                statusSummary.put(key, val.asText());
            }
            if (val != null && val.isArray() && arrayCounts != null) {
                arrayCounts.put(key, val.size());
            }
            if (isBetterPrimaryArray(key, val, best, true)) {
                best = new PrimaryArrayHit(key, val);
            }
        }
        return best;
    }

    static JsonNode findPrimaryJsonArray(JsonNode root, boolean preferWrapperFields) {
        if (root == null) {
            return null;
        }
        if (root.isArray()) {
            return root;
        }
        if (!root.isObject()) {
            return null;
        }
        PrimaryArrayHit best = null;
        Iterator<Map.Entry<String, JsonNode>> fields = root.fields();
        while (fields.hasNext()) {
            Map.Entry<String, JsonNode> entry = fields.next();
            if (isBetterPrimaryArray(entry.getKey(), entry.getValue(), best, preferWrapperFields)) {
                best = new PrimaryArrayHit(entry.getKey(), entry.getValue());
            }
        }
        return best != null ? best.array() : null;
    }

    private static boolean isBetterPrimaryArray(
            String key, JsonNode val, PrimaryArrayHit current, boolean preferWrapperFields) {
        if (val == null || !val.isArray() || val.isEmpty()) {
            return false;
        }
        return current == null
                || (preferWrapperFields && WRAPPER_ARRAY_FIELDS.contains(key.toLowerCase(Locale.ROOT)))
                || val.size() > current.array().size();
    }

    private static String formatTruncatedJsonArray(
            String toolCallId, JsonNode array, String wrapperField, Map<String, String> statusSummary,
            Map<String, Integer> arrayCounts, int totalChars, int maxChars,
            boolean hasRecallTool, OffloadResult offload) {
        int total = array.size();
        String header = buildJsonArrayHeader(total, wrapperField, statusSummary, arrayCounts, totalChars);
        String lastItem = total > 0 ? safePrefix(array.get(total - 1).toString(), Math.max(120, maxChars / 4)) : "";
        String footer = buildFooter(toolCallId, hasRecallTool, offload, true);
        int keyCharBudget = Math.min(MAX_OMITTED_KEYS_CHARS, Math.max(80, maxChars / 4));
        int omittedReserve = keyCharBudget + 120;
        int headBudget = Math.max(0, maxChars - header.length() - lastItem.length() - footer.length()
                - omittedReserve - 40);
        List<String> keptHead = headBudget > 0
                ? collectWithinBudget(Math.max(0, total - 1), i -> array.get(i).toString(), headBudget, 4)
                : List.of();
        int omittedStart = keptHead.size();
        int omittedEnd = Math.max(omittedStart, total - 1);

        StringBuilder sb = new StringBuilder(header).append("前 ").append(keptHead.size()).append(" 条样本:\n");
        keptHead.forEach(item -> sb.append("  ").append(item).append("\n"));
        appendOmittedKeys(sb, "条", "省略主键", omittedStart, omittedEnd, keyCharBudget,
                i -> extractPrimaryKey(array.get(i)));
        if (total > 0 && omittedStart < total) {
            sb.append("最后 1 条样本:\n  ").append(lastItem).append("\n");
        }
        return assembleWithFooter(sb.toString(), footer, maxChars);
    }

    private static String buildJsonArrayHeader(
            int total, String wrapperField, Map<String, String> statusSummary,
            Map<String, Integer> arrayCounts, int totalChars) {
        StringBuilder header = new StringBuilder("[JSON 数组已截断 | 总条数=").append(total);
        if (wrapperField != null) {
            header.append(" | 字段=").append(wrapperField);
        }
        header.append(" | 原长度=").append(totalChars).append(" 字符]\n");
        if (!statusSummary.isEmpty()) {
            header.append("状态字段: ").append(statusSummary).append("\n");
        }
        if (arrayCounts != null && arrayCounts.size() >= 2) {
            header.append("各数组字段条数: ").append(arrayCounts).append("\n");
        }
        return header.toString();
    }

    private static List<String> collectWithinBudget(
            int maxCount, java.util.function.IntFunction<String> itemAt, int budget, int sepCost) {
        List<String> kept = new ArrayList<>();
        int used = 0;
        for (int i = 0; i < maxCount; i++) {
            String item = itemAt.apply(i);
            if (!kept.isEmpty() && used + item.length() + sepCost > budget) {
                break;
            }
            if (kept.isEmpty() && item.length() > budget) {
                kept.add(safePrefix(item, budget));
                break;
            }
            kept.add(item);
            used += item.length() + sepCost;
        }
        return kept;
    }

    private static String tryTruncateTable(
            String toolCallId,
            String rawOutput,
            ParsedOutput parsed,
            int maxChars,
            boolean hasRecallTool,
            OffloadResult offload) {
        List<String> nonEmpty = parsed.nonEmptyLines();
        if (nonEmpty.size() < 3) {
            return null;
        }
        if (isMarkdownTable(nonEmpty)) {
            return formatTruncatedTable(toolCallId, "Markdown 表格", List.of(nonEmpty.get(0), nonEmpty.get(1)),
                    nonEmpty.subList(2, nonEmpty.size()), "|", rawOutput.length(), maxChars, hasRecallTool, offload);
        }
        String delimiter = detectDelimitedTable(nonEmpty, 5);
        if (delimiter == null) {
            return null;
        }
        return formatTruncatedTable(toolCallId, "\t".equals(delimiter) ? "TSV 表格" : "CSV 表格",
                List.of(nonEmpty.get(0)), nonEmpty.subList(1, nonEmpty.size()),
                delimiter, rawOutput.length(), maxChars, hasRecallTool, offload);
    }

    private static String formatTruncatedTable(
            String toolCallId, String tableLabel, List<String> headerLines, List<String> dataRows,
            String delimiter, int totalChars, int maxChars, boolean hasRecallTool, OffloadResult offload) {
        int totalRows = dataRows.size();
        StringBuilder sb = new StringBuilder("[").append(tableLabel).append("已截断 | 数据总行数=")
                .append(totalRows).append(" | 原长度=").append(totalChars).append(" 字符]\n");
        headerLines.forEach(hl -> sb.append(hl).append("\n"));
        String footer = buildFooter(toolCallId, hasRecallTool, offload, true);
        String lastRow = totalRows > 0 ? safePrefix(dataRows.get(totalRows - 1), Math.max(120, maxChars / 4)) : "";
        int keyCharBudget = Math.min(MAX_OMITTED_KEYS_CHARS, Math.max(80, maxChars / 4));
        int omittedReserve = keyCharBudget + 120;
        int headBudget = Math.max(0, maxChars - sb.length() - lastRow.length() - footer.length()
                - omittedReserve - 20);
        List<String> keptHead = headBudget > 0
                ? collectWithinBudget(Math.max(0, totalRows - 1), dataRows::get, headBudget, 1)
                : List.of();
        keptHead.forEach(row -> sb.append(row).append("\n"));
        int omittedStart = keptHead.size();
        appendOmittedKeys(sb, "行", "省略首列主键", omittedStart, Math.max(omittedStart, totalRows - 1),
                keyCharBudget, i -> {
                    String key = extractFirstTableColumn(dataRows.get(i), delimiter);
                    return CommonUtils.isBlank(key) ? null : new PrimaryKeyHit(null, key);
                });
        if (totalRows > 0 && omittedStart < totalRows) {
            sb.append(lastRow).append("\n");
        }
        return assembleWithFooter(sb.toString(), footer, maxChars);
    }

    private static void appendOmittedKeys(
            StringBuilder sb, String unit, String keyDesc, int start, int end, int keyCharBudget,
            java.util.function.IntFunction<PrimaryKeyHit> extractor) {
        if (end <= start) {
            return;
        }
        List<String> shownKeys = new ArrayList<>();
        String keyName = null;
        int totalKeyCount = 0;
        int usedChars = 0;
        for (int i = start; i < end; i++) {
            PrimaryKeyHit hit = extractor.apply(i);
            if (hit == null) {
                continue;
            }
            if (keyName == null && hit.keyName() != null) {
                keyName = hit.keyName();
            }
            totalKeyCount++;
            int sepCost = shownKeys.isEmpty() ? 0 : 2;
            if (shownKeys.size() < MAX_OMITTED_KEY_COUNT
                    && (shownKeys.isEmpty() || usedChars + sepCost + hit.value().length() <= keyCharBudget)) {
                String val = shownKeys.isEmpty() && hit.value().length() > keyCharBudget
                        ? safePrefix(hit.value(), keyCharBudget)
                        : hit.value();
                shownKeys.add(val);
                usedChars += sepCost + val.length();
            }
        }
        sb.append("... 省略中间 ").append(end - start).append(" ").append(unit);
        if (!shownKeys.isEmpty()) {
            sb.append(" | ").append(keyDesc).append(keyName != null ? "(" + keyName + ")" : "")
                    .append(": ").append(String.join(", ", shownKeys));
            int remaining = totalKeyCount - shownKeys.size();
            if (remaining > 0) {
                sb.append(" 等共 ").append(totalKeyCount).append(" 个（其余 ").append(remaining).append(" 个已省略）");
            }
        }
        sb.append(" ...\n");
    }

    private static String truncateLogOutput(
            String toolCallId,
            String[] lines,
            int rawLength,
            int maxChars,
            boolean hasRecallTool) {
        Set<Integer> selected = selectLogIndices(lines);
        String footer = buildFooter(toolCallId, hasRecallTool, null, false);
        int bodyBudget = Math.max(120, maxChars - footer.length() - 96);
        StringBuilder sb = new StringBuilder("[日志/堆栈已截断 | 总行数=")
                .append(lines.length).append(" | 原长度=").append(rawLength).append(" 字符]\n");
        int prev = -1;
        for (int idx : selected) {
            if (prev >= 0 && idx > prev + 1) {
                sb.append("... 省略 ").append(idx - prev - 1).append(" 行 ...\n");
            }
            if (sb.length() + lines[idx].length() + 1 > bodyBudget) {
                int remaining = bodyBudget - sb.length();
                if (remaining > 20) {
                    sb.append(safePrefix(lines[idx], remaining)).append("\n");
                }
                sb.append("... (超出日志预览上限，其余行已省略) ...\n");
                break;
            }
            sb.append(lines[idx]).append("\n");
            prev = idx;
        }
        return assembleWithFooter(sb.toString(), footer, maxChars);
    }

    private static Set<Integer> selectLogIndices(String[] lines) {
        int total = lines.length;
        int effectiveTotal = total > 1 && lines[total - 1].isEmpty() ? total - 1 : total;
        Set<Integer> indices = new TreeSet<>();
        for (int i = 0; i < Math.min(15, effectiveTotal); i++) {
            indices.add(i);
        }
        for (int i = 0; i < effectiveTotal; i++) {
            if (LOG_ERROR_PATTERN.matcher(lines[i]).find()) {
                for (int j = Math.max(0, i - 2); j <= Math.min(effectiveTotal - 1, i + 2); j++) {
                    indices.add(j);
                }
            }
        }
        for (int i = Math.max(0, effectiveTotal - 15); i < effectiveTotal; i++) {
            indices.add(i);
        }
        return indices;
    }

    private static String truncatePlainText(
            String toolCallId, String rawOutput, int maxChars, boolean hasRecallTool, OffloadResult offload) {
        String footer = buildFooter(toolCallId, hasRecallTool, offload, false);
        int contentBudget = Math.max(100, maxChars - footer.length() - 80);
        int headLimit = (contentBudget * 2) / 3;
        int tailLimit = Math.max(40, contentBudget - headLimit);
        String head = safePrefix(rawOutput, headLimit);
        int lastNewline = head.lastIndexOf('\n');
        if (lastNewline > headLimit / 2) {
            head = head.substring(0, lastNewline);
        }
        String tail = safeSuffix(rawOutput, tailLimit);
        int firstNewline = tail.indexOf('\n');
        if (firstNewline >= 0 && firstNewline < tailLimit / 2) {
            tail = tail.substring(firstNewline + 1);
        }
        int omitted = Math.max(0, rawOutput.length() - head.length() - tail.length());
        String body = head + "\n... [已省略 " + omitted + " 字符 / 原总长 " + rawOutput.length() + " 字符] ...\n"
                + tail + "\n";
        return assembleWithFooter(body, footer, maxChars);
    }

    private static String buildFooter(
            String toolCallId, boolean hasRecallTool, OffloadResult offload, boolean warnNoEstimation) {
        StringBuilder sb = new StringBuilder();
        if (warnNoEstimation) {
            sb.append("[提示] 禁止基于截断样本直接估算或统计总数，请基于完整数据计算。");
        }
        if (offload != null && offload.isPresent()) {
            appendLine(sb, "[沙箱只读文件已外置] file_id=" + offload.fileId()
                    + " | filename=" + offload.filename() + " | rows=" + offload.rowCount()
                    + (offload.columns().isEmpty() ? "" : " | columns=" + String.join(", ", offload.columns())));
        }
        if (hasRecallTool && !CommonUtils.isBlank(toolCallId)) {
            appendLine(sb, "[完整回查] 可调用 get_tool_call_result(tool_call_id=\""
                    + toolCallId + "\") 分段或按关键词读取原始输出。");
        }
        return sb.toString();
    }

    private static void appendLine(StringBuilder sb, String line) {
        if (!sb.isEmpty()) {
            sb.append("\n");
        }
        sb.append(line);
    }

    private static StructuredListMeta detectStructuredList(ParsedOutput parsed) {
        JsonNode root = parsed.json();
        return root != null
                ? detectJsonStructuredList(root)
                : detectTableStructuredList(parsed.nonEmptyLines());
    }

    private static StructuredListMeta detectJsonStructuredList(JsonNode root) {
        JsonNode array = root.isArray() && !root.isEmpty() ? root : null;
        if (array == null && root.isObject()) {
            PrimaryArrayHit hit = inspectJsonObject(root, new ArrayList<>(), new LinkedHashMap<>());
            array = hit != null && hit.array().size() >= 2 ? hit.array() : null;
        }
        if (array == null || array.isEmpty()) {
            return null;
        }
        Set<String> cols = new LinkedHashSet<>();
        for (int i = 0; i < Math.min(array.size(), 5); i++) {
            JsonNode item = array.get(i);
            if (item != null && item.isObject()) {
                item.fieldNames().forEachRemaining(cols::add);
            }
        }
        return new StructuredListMeta("json", List.copyOf(cols), array.size());
    }

    private static StructuredListMeta detectTableStructuredList(List<String> nonEmpty) {
        if (nonEmpty.size() < 3) {
            return null;
        }
        if (isMarkdownTable(nonEmpty)) {
            return new StructuredListMeta("md", parseMarkdownHeader(nonEmpty.get(0)), nonEmpty.size() - 2);
        }
        String sep = detectDelimitedTable(nonEmpty, 5);
        if (sep == null) {
            return null;
        }
        List<String> rawCols = "\t".equals(sep)
                ? List.of(nonEmpty.get(0).split("\t", -1))
                : splitCsvRow(nonEmpty.get(0));
        return new StructuredListMeta(
                "\t".equals(sep) ? "tsv" : "csv",
                rawCols.stream().map(String::strip).toList(),
                nonEmpty.size() - 1);
    }

    static List<String> extractNonEmptyLines(String text) {
        return text.lines().filter(l -> !l.isBlank()).toList();
    }

    static boolean isMarkdownTable(List<String> nonEmpty) {
        return nonEmpty.get(0).contains("|") && MD_SEPARATOR_PATTERN.matcher(nonEmpty.get(1)).matches();
    }

    private static PrimaryKeyHit extractPrimaryKey(JsonNode node) {
        if (node == null || !node.isObject()) {
            return null;
        }
        for (String key : PRIMARY_KEY_CANDIDATES) {
            JsonNode val = node.get(key);
            if (val != null && val.isValueNode() && !val.asText().isBlank()) {
                return new PrimaryKeyHit(key, val.asText());
            }
        }
        return null;
    }

    static String detectDelimitedTable(List<String> nonEmptyLines, int maxCheckRows) {
        int checkLimit = Math.min(nonEmptyLines.size(), Math.max(2, maxCheckRows));
        for (String sep : List.of("\t", ",")) {
            int firstCols = countColumns(nonEmptyLines.get(0), sep);
            if (firstCols >= 2 && nonEmptyLines.subList(1, checkLimit)
                    .stream().allMatch(l -> countColumns(l, sep) == firstCols)) {
                return sep;
            }
        }
        return null;
    }

    private static int countColumns(String line, String sep) {
        return "\t".equals(sep) ? line.split("\t", -1).length : splitCsvRow(line).size();
    }

    private static String extractFirstTableColumn(String row, String delimiter) {
        if ("|".equals(delimiter)) {
            String t = row.strip();
            t = t.startsWith("|") ? t.substring(1) : t;
            int pipe = t.indexOf('|');
            return (pipe >= 0 ? t.substring(0, pipe) : t).strip();
        }
        if ("\t".equals(delimiter)) {
            int tab = row.indexOf('\t');
            return (tab >= 0 ? row.substring(0, tab) : row).strip();
        }
        List<String> cols = splitCsvRow(row);
        return cols.isEmpty() ? "" : cols.get(0).strip();
    }

    private static List<String> splitCsvRow(String row) {
        List<String> cols = new ArrayList<>();
        StringBuilder cur = new StringBuilder();
        boolean inQuotes = false;
        for (int i = 0; i < row.length(); i++) {
            char c = row.charAt(i);
            if (c == '"' && inQuotes && i + 1 < row.length() && row.charAt(i + 1) == '"') {
                cur.append('"');
                i++;
            } else if (c == '"') {
                inQuotes = !inQuotes;
            } else if (c == ',' && !inQuotes) {
                cols.add(cur.toString());
                cur.setLength(0);
            } else {
                cur.append(c);
            }
        }
        cols.add(cur.toString());
        return cols;
    }

    private static List<String> parseMarkdownHeader(String headerLine) {
        String s = headerLine.strip();
        s = s.startsWith("|") ? s.substring(1) : s;
        s = s.endsWith("|") ? s.substring(0, s.length() - 1) : s;
        return java.util.Arrays.stream(s.split("\\|", -1)).map(String::strip).toList();
    }

    private static boolean isLogOrStackTrace(String raw) {
        return raw.contains("\n") && (LOG_ERROR_PATTERN.matcher(raw).find() || raw.contains("\tat "));
    }

    private static String maskPattern(String input, Pattern pattern, String mask) {
        return pattern.matcher(input).replaceAll(m -> Matcher.quoteReplacement(m.group(1) + mask + m.group(3)));
    }

    private record PrimaryKeyHit(String keyName, String value) {
    }

    private record PrimaryArrayHit(String fieldName, JsonNode array) {
    }

    private record StructuredListMeta(String extension, List<String> columns, int rowCount) {
    }
}
