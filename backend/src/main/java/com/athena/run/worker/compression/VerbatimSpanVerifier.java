package com.athena.run.worker.compression;

import com.athena.config.JacksonConfig;
import com.athena.run.worker.compression.CompressionModels.EpisodeFact;
import com.athena.run.worker.compression.CompressionModels.EpisodePayload;
import com.athena.run.worker.compression.CompressionModels.EpisodeResponse;
import com.athena.run.worker.compression.CompressionModels.LedgerPatch;
import com.athena.run.worker.compression.CompressionModels.ProtocolToolRecord;
import com.athena.run.worker.compression.CompressionModels.VerificationResult;
import com.athena.run.worker.compression.CompressionModels.VerificationStatus;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 通用逐字引文与结构边界核验器：执行 4 项领域无关规则，拦截伪造引用、非原文改写与跨行/跨对象串值，
 * 并提供局部剔除修复（REPAIRED）及零 LLM 改写的确定性抽取式回退构建器。
 */
public final class VerbatimSpanVerifier {

    private static final ObjectMapper JSON_MAPPER = JacksonConfig.sharedJsonMapper();
    private static final Pattern WHITESPACE_PATTERN = Pattern.compile("[\\s\\u3000]+");
    private static final Pattern JSON_PUNCT_SPACE_PATTERN = Pattern.compile("\\s*([:,{}\\[\\]])\\s*");
    private static final Pattern MD_SEPARATOR_PATTERN = Pattern.compile(
            "^\\s*\\|?\\s*:?-{3,}:?\\s*(\\|\\s*:?-{3,}:?\\s*)+\\|?\\s*$");
    private static final int PLAIN_TEXT_COOCCURRENCE_WINDOW = 400;

    private VerbatimSpanVerifier() {
    }

    /** 核验输入基准：涵盖合法证据指针白名单、脱敏原文本映射、子 L0 已核验引文与既有账本 ID 集合。 */
    public record VerificationInput(
            int level,
            Set<String> allowedEvidenceRefs,
            Map<String, String> sourceTextByRef,
            Set<String> childVerifiedSpans,
            Set<String> existingLedgerIds) {

        public VerificationInput {
            allowedEvidenceRefs = allowedEvidenceRefs == null ? Set.of() : Set.copyOf(allowedEvidenceRefs);
            sourceTextByRef = sourceTextByRef == null ? Map.of() : Map.copyOf(sourceTextByRef);
            childVerifiedSpans = childVerifiedSpans == null ? Set.of() : Set.copyOf(childVerifiedSpans);
            existingLedgerIds = existingLedgerIds == null ? Set.of() : Set.copyOf(existingLedgerIds);
        }
    }

    /** 抽取式回退所需的单轮源文本。 */
    public record SourceTurn(String evidenceRef, String role, String text) {
    }

    /** 执行 4 项通用核验，输出 VERIFIED / REPAIRED / NEEDS_RETRY。 */
    public static VerificationResult verify(EpisodeResponse candidate, VerificationInput input) {
        if (candidate == null || input == null) {
            return new VerificationResult(VerificationStatus.NEEDS_RETRY, null, List.of("empty_response"), 1, true);
        }
        Set<String> normalizedChildSpans = normalizeSet(input.childVerifiedSpans());
        Map<String, NormalizedSource> normalizedSources = buildNormalizedSources(input.sourceTextByRef());
        Set<String> batchPatchIds = collectPatchIds(candidate.ledgerPatches());
        Map<String, String> supersedesGraph = buildSupersedesGraph(candidate.ledgerPatches());

        VerificationTracker tracker = new VerificationTracker();
        List<EpisodeFact> validFacts = new ArrayList<>();
        for (EpisodeFact fact : candidate.facts()) {
            if (verifyFact(fact, input, normalizedSources, normalizedChildSpans, tracker)) {
                validFacts.add(fact);
            }
        }
        List<LedgerPatch> validPatches = new ArrayList<>();
        for (LedgerPatch patch : candidate.ledgerPatches()) {
            if (verifyPatch(patch, input, batchPatchIds, supersedesGraph, normalizedSources, normalizedChildSpans, tracker)) {
                validPatches.add(patch);
            }
        }
        List<String> validRefs = filterEvidenceRefs(candidate.evidenceRefs(), input.allowedEvidenceRefs(), tracker);

        EpisodeResponse cleaned = new EpisodeResponse(candidate.summary(), validFacts, validPatches, validRefs);
        if (tracker.rejectedCount == 0 && !tracker.hasCriticalViolation) {
            return new VerificationResult(VerificationStatus.VERIFIED, cleaned, List.of(), 0, false);
        }
        boolean intact = isStructureIntact(cleaned, candidate);
        if (tracker.hasCriticalViolation) {
            return new VerificationResult(
                    VerificationStatus.NEEDS_RETRY, cleaned, tracker.mismatchedSpans, tracker.rejectedCount, true);
        }
        VerificationStatus status = intact ? VerificationStatus.REPAIRED : VerificationStatus.NEEDS_RETRY;
        return new VerificationResult(status, cleaned, tracker.mismatchedSpans, tracker.rejectedCount, false);
    }

    /** 判断核验结果在重试后是否具备局部修复可用性。 */
    public static boolean canRepair(VerificationResult result) {
        if (result == null || result.cleanedResponse() == null) {
            return false;
        }
        EpisodeResponse cleaned = result.cleanedResponse();
        return !isBlank(cleaned.summary()) && (!cleaned.facts().isEmpty() || !cleaned.ledgerPatches().isEmpty());
    }

    /** 确定性抽取式回退：保留每轮首尾句与完整协议工具索引，零 LLM 改写。 */
    public static EpisodePayload buildExtractiveFallback(
            List<SourceTurn> turns, List<ProtocolToolRecord> toolRecords) {
        List<EpisodeFact> facts = new ArrayList<>();
        Set<String> refs = new LinkedHashSet<>();
        StringBuilder summary = new StringBuilder();
        if (turns != null) {
            for (SourceTurn turn : turns) {
                if (turn == null || isBlank(turn.text())) {
                    continue;
                }
                String excerpt = extractFirstAndLastSentence(turn.text());
                if (excerpt.isBlank()) {
                    continue;
                }
                if (!summary.isEmpty()) {
                    summary.append(" / ");
                }
                summary.append(turn.role() != null ? turn.role() : "msg").append(": ").append(excerpt);
                String ref = !isBlank(turn.evidenceRef()) ? turn.evidenceRef() : "extractive";
                refs.add(ref);
                facts.add(new EpisodeFact(excerpt, null, null, ref, List.of(excerpt)));
            }
        }
        List<ProtocolToolRecord> safeTools = toolRecords == null ? List.of() : List.copyOf(toolRecords);
        for (ProtocolToolRecord tool : safeTools) {
            if (tool != null && !isBlank(tool.protocolToolCallId())) {
                refs.add("tool_call_id:" + tool.protocolToolCallId());
            }
        }
        String summaryText = summary.isEmpty() ? "确定性抽取式归档分块。" : ToolOutputIngressSupport.safePrefix(summary.toString(), 400);
        return new EpisodePayload(summaryText, facts, safeTools, new ArrayList<>(refs));
    }

    /** 空白折算与全角/半角引号规范化。 */
    public static String normalizeText(String raw) {
        if (raw == null || raw.isEmpty()) {
            return "";
        }
        String replaced = raw
                .replace('\u201C', '"').replace('\u201D', '"')
                .replace('\u2018', '\'').replace('\u2019', '\'')
                .replace('\uFF02', '"').replace('\uFF07', '\'');
        return WHITESPACE_PATTERN.matcher(replaced).replaceAll(" ").trim();
    }

    private static boolean verifyFact(
            EpisodeFact fact,
            VerificationInput input,
            Map<String, NormalizedSource> sources,
            Set<String> childSpans,
            VerificationTracker tracker) {
        if (fact == null || isBlank(fact.fact())) {
            tracker.recordMinor("blank_fact");
            return false;
        }
        if (!hasValidSpanCount(fact.verbatimSpans())) {
            tracker.recordMinor("invalid_fact_span_count");
            return false;
        }
        return verifyEvidenceAndSpans(fact.evidenceRef(), fact.verbatimSpans(), input, sources, childSpans, tracker);
    }

    private static boolean verifyPatch(
            LedgerPatch patch,
            VerificationInput input,
            Set<String> batchPatchIds,
            Map<String, String> supersedesGraph,
            Map<String, NormalizedSource> sources,
            Set<String> childSpans,
            VerificationTracker tracker) {
        if (patch == null || !isValidPatchSchema(patch, input.existingLedgerIds(), batchPatchIds, supersedesGraph)) {
            tracker.recordMinor("invalid_patch_schema:" + (patch != null ? patch.id() : "null"));
            return false;
        }
        if (!hasValidSpanCount(patch.verbatimSpans())) {
            tracker.recordMinor("invalid_patch_span_count:" + patch.id());
            return false;
        }
        return verifyEvidenceAndSpans(patch.evidenceRef(), patch.verbatimSpans(), input, sources, childSpans, tracker);
    }

    private static boolean isValidPatchSchema(
            LedgerPatch patch, Set<String> existingIds, Set<String> batchIds, Map<String, String> graph) {
        if (isBlank(patch.id()) || isBlank(patch.text())
                || !CompressionModels.VALID_LEDGER_KINDS.contains(patch.kind())
                || !CompressionModels.VALID_LEDGER_OPS.contains(patch.op())
                || !CompressionModels.VALID_LEDGER_STATUSES.contains(patch.status())) {
            return false;
        }
        if ("supersede".equals(patch.op())) {
            String target = patch.supersedesId();
            if (isBlank(target) || target.equals(patch.id())) {
                return false;
            }
            if (!existingIds.contains(target) && !batchIds.contains(target)) {
                return false;
            }
            return !hasSupersedesCycle(patch.id(), graph);
        }
        return true;
    }

    private static boolean hasSupersedesCycle(String startId, Map<String, String> graph) {
        Set<String> visited = new HashSet<>();
        String cur = startId;
        while (cur != null && graph.containsKey(cur)) {
            if (!visited.add(cur)) {
                return true;
            }
            cur = graph.get(cur);
        }
        return false;
    }

    private static boolean verifyEvidenceAndSpans(
            String evidenceRef,
            List<String> spans,
            VerificationInput input,
            Map<String, NormalizedSource> sources,
            Set<String> childSpans,
            VerificationTracker tracker) {
        if (isBlank(evidenceRef) || !input.allowedEvidenceRefs().contains(evidenceRef)) {
            tracker.recordCritical("forged_evidence_ref:" + evidenceRef);
            return false;
        }
        List<String> normalizedSpans = new ArrayList<>(spans.size());
        for (String span : spans) {
            String norm = normalizeText(span);
            if (norm.isEmpty()) {
                tracker.recordMinor("empty_span");
                return false;
            }
            normalizedSpans.add(norm);
        }
        if (input.level() == 1) {
            for (String ns : normalizedSpans) {
                if (!childSpans.contains(ns)) {
                    tracker.recordCritical("l1_span_not_in_children:" + ns);
                    return false;
                }
            }
            return true;
        }
        NormalizedSource source = sources.get(evidenceRef);
        if (source == null) {
            tracker.recordCritical("missing_source_text:" + evidenceRef);
            return false;
        }
        for (String ns : normalizedSpans) {
            if (!source.fullNormalized().contains(ns)) {
                tracker.recordCritical("non_verbatim_span:" + ns);
                return false;
            }
        }
        if (normalizedSpans.size() >= 2 && !checkCooccurrence(source, normalizedSpans)) {
            tracker.recordCritical("cross_boundary_contamination:" + String.join(" | ", normalizedSpans));
            return false;
        }
        return true;
    }

    private static boolean checkCooccurrence(NormalizedSource source, List<String> normalizedSpans) {
        if (!source.recordUnits().isEmpty()) {
            List<String> spansToMatch = source.jsonRecordUnits()
                    ? normalizedSpans.stream().map(VerbatimSpanVerifier::normalizeJsonSpacing).toList()
                    : normalizedSpans;
            for (String unit : source.recordUnits()) {
                if (containsAll(unit, spansToMatch)) {
                    return true;
                }
            }
            return false;
        }
        return cooccursWithinWindow(source.fullNormalized(), normalizedSpans, PLAIN_TEXT_COOCCURRENCE_WINDOW);
    }

    private static boolean containsAll(String text, List<String> spans) {
        for (String s : spans) {
            if (!text.contains(s)) {
                return false;
            }
        }
        return true;
    }

    private static boolean cooccursWithinWindow(String fullText, List<String> spans, int maxWindow) {
        List<List<Integer>> positionsList = new ArrayList<>(spans.size());
        for (String s : spans) {
            List<Integer> positions = findAllOccurrences(fullText, s);
            if (positions.isEmpty()) {
                return false;
            }
            positionsList.add(positions);
        }
        // 以首条 span 的每个命中点为锚，检查其余所有 span 是否在 +-maxWindow 内共现
        for (int anchor : positionsList.get(0)) {
            if (allWithinWindow(anchor, positionsList, maxWindow)) {
                return true;
            }
        }
        return false;
    }

    private static boolean allWithinWindow(int anchor, List<List<Integer>> positionsList, int maxWindow) {
        for (int i = 1; i < positionsList.size(); i++) {
            boolean found = false;
            for (int pos : positionsList.get(i)) {
                if (Math.abs(pos - anchor) <= maxWindow) {
                    found = true;
                    break;
                }
            }
            if (!found) {
                return false;
            }
        }
        return true;
    }

    private static List<Integer> findAllOccurrences(String text, String needle) {
        List<Integer> out = new ArrayList<>();
        int idx = text.indexOf(needle);
        while (idx >= 0 && out.size() < 32) {
            out.add(idx);
            idx = text.indexOf(needle, idx + 1);
        }
        return out;
    }

    private static List<String> filterEvidenceRefs(
            List<String> refs, Set<String> allowed, VerificationTracker tracker) {
        List<String> valid = new ArrayList<>();
        if (refs == null) {
            return valid;
        }
        for (String ref : refs) {
            if (allowed.contains(ref)) {
                valid.add(ref);
            } else {
                tracker.recordCritical("forged_top_evidence_ref:" + ref);
            }
        }
        return valid;
    }

    private static boolean isStructureIntact(EpisodeResponse cleaned, EpisodeResponse original) {
        if (isBlank(cleaned.summary())) {
            return false;
        }
        if (original.facts().isEmpty() && original.ledgerPatches().isEmpty()) {
            return true;
        }
        return !cleaned.facts().isEmpty() || !cleaned.ledgerPatches().isEmpty();
    }

    private static boolean hasValidSpanCount(List<String> spans) {
        return spans != null && !spans.isEmpty() && spans.size() <= 3;
    }

    private static Set<String> collectPatchIds(List<LedgerPatch> patches) {
        Set<String> ids = new HashSet<>();
        if (patches != null) {
            for (LedgerPatch p : patches) {
                if (p != null && !isBlank(p.id())) {
                    ids.add(p.id());
                }
            }
        }
        return ids;
    }

    private static Map<String, String> buildSupersedesGraph(List<LedgerPatch> patches) {
        Map<String, String> graph = new HashMap<>();
        if (patches != null) {
            for (LedgerPatch p : patches) {
                if (p != null && !isBlank(p.id()) && !isBlank(p.supersedesId())) {
                    graph.put(p.id(), p.supersedesId());
                }
            }
        }
        return graph;
    }

    private static Set<String> normalizeSet(Set<String> raw) {
        Set<String> out = new HashSet<>();
        for (String s : raw) {
            String n = normalizeText(s);
            if (!n.isEmpty()) {
                out.add(n);
            }
        }
        return out;
    }

    private static Map<String, NormalizedSource> buildNormalizedSources(Map<String, String> sourceTextByRef) {
        Map<String, NormalizedSource> out = new HashMap<>();
        for (Map.Entry<String, String> entry : sourceTextByRef.entrySet()) {
            String raw = entry.getValue() == null ? "" : entry.getValue();
            String trimmed = raw.strip();
            List<String> jsonUnits = extractJsonArrayElementUnits(trimmed);
            if (!jsonUnits.isEmpty()) {
                out.put(entry.getKey(), new NormalizedSource(normalizeText(raw), jsonUnits, true));
            } else {
                out.put(entry.getKey(), new NormalizedSource(normalizeText(raw), extractTableRowUnits(raw), false));
            }
        }
        return out;
    }

    private static List<String> extractJsonArrayElementUnits(String trimmed) {
        if (!(trimmed.startsWith("[") || trimmed.startsWith("{"))) {
            return List.of();
        }
        try {
            JsonNode root = JSON_MAPPER.readTree(trimmed);
            JsonNode array = findPrimaryArray(root);
            if (array == null || array.size() < 2) {
                return List.of();
            }
            List<String> units = new ArrayList<>(array.size());
            for (JsonNode elem : array) {
                units.add(normalizeJsonSpacing(normalizeText(elem.toString())));
            }
            return units;
        } catch (Exception e) {
            return List.of();
        }
    }

    private static String normalizeJsonSpacing(String normalized) {
        if (normalized == null || normalized.isEmpty()) {
            return "";
        }
        return JSON_PUNCT_SPACE_PATTERN.matcher(normalized).replaceAll("$1");
    }

    private static JsonNode findPrimaryArray(JsonNode root) {
        if (root == null) {
            return null;
        }
        if (root.isArray()) {
            return root;
        }
        if (!root.isObject()) {
            return null;
        }
        JsonNode best = null;
        Iterator<Map.Entry<String, JsonNode>> fields = root.fields();
        while (fields.hasNext()) {
            JsonNode val = fields.next().getValue();
            if (val != null && val.isArray() && (best == null || val.size() > best.size())) {
                best = val;
            }
        }
        return best;
    }

    private static List<String> extractTableRowUnits(String raw) {
        String[] lines = raw.split("\\r?\\n", -1);
        List<String> nonEmpty = new ArrayList<>();
        for (String line : lines) {
            if (!line.isBlank()) {
                nonEmpty.add(line);
            }
        }
        if (nonEmpty.size() < 3) {
            return List.of();
        }
        if (nonEmpty.get(0).contains("|") && MD_SEPARATOR_PATTERN.matcher(nonEmpty.get(1)).matches()) {
            return nonEmpty.subList(2, nonEmpty.size()).stream().map(VerbatimSpanVerifier::normalizeText).toList();
        }
        for (String sep : List.of("\t", ",")) {
            int cols = countDelimitedColumns(nonEmpty.get(0), sep);
            if (cols >= 2 && countDelimitedColumns(nonEmpty.get(1), sep) == cols) {
                return nonEmpty.subList(1, nonEmpty.size()).stream().map(VerbatimSpanVerifier::normalizeText).toList();
            }
        }
        return List.of();
    }

    private static int countDelimitedColumns(String line, String sep) {
        if ("\t".equals(sep)) {
            return line.split("\t", -1).length;
        }
        int cols = 1;
        boolean inQuotes = false;
        for (int i = 0; i < line.length(); i++) {
            char c = line.charAt(i);
            if (c == '"' && inQuotes && i + 1 < line.length() && line.charAt(i + 1) == '"') {
                i++;
            } else if (c == '"') {
                inQuotes = !inQuotes;
            } else if (c == ',' && !inQuotes) {
                cols++;
            }
        }
        return cols;
    }

    private static String extractFirstAndLastSentence(String text) {
        String norm = normalizeText(text);
        if (norm.length() <= 160) {
            return norm;
        }
        String[] parts = norm.split("(?<=[。！？.!?])\\s*");
        if (parts.length <= 1) {
            return ToolOutputIngressSupport.safePrefix(norm, 120) + " ... "
                    + ToolOutputIngressSupport.safeSuffix(norm, 60);
        }
        String first = parts[0].trim();
        String last = parts[parts.length - 1].trim();
        return first.equals(last) ? first : first + " ... " + last;
    }

    private static boolean isBlank(String s) {
        return s == null || s.isBlank();
    }

    private record NormalizedSource(String fullNormalized, List<String> recordUnits, boolean jsonRecordUnits) {
    }

    private static final class VerificationTracker {
        int rejectedCount;
        boolean hasCriticalViolation;
        final List<String> mismatchedSpans = new ArrayList<>();

        void recordMinor(String reason) {
            rejectedCount++;
            mismatchedSpans.add(reason);
        }

        void recordCritical(String reason) {
            rejectedCount++;
            hasCriticalViolation = true;
            mismatchedSpans.add(reason);
        }
    }
}
