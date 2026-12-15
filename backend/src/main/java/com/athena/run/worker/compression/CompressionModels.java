package com.athena.run.worker.compression;

import com.athena.common.PromptBoundarySanitizer;
import com.athena.config.JacksonConfig;
import com.athena.run.entity.SessionContextEpisodeEntity;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 上下文压缩算法 v2 核心数据结构、Strict json_schema 定义、确定性 Ledger 归并及文本渲染器。
 */
public final class CompressionModels {

    private static final ObjectMapper JSON_MAPPER = JacksonConfig.sharedJsonMapper();

    public static final String EPISODE_V2_SCHEMA_NAME = "context_episode_v2";
    public static final Set<String> VALID_LEDGER_KINDS =
            Set.of("goal", "constraint", "decision", "todo", "gate");
    public static final Set<String> VALID_LEDGER_OPS = Set.of("upsert", "supersede", "close");
    public static final Set<String> VALID_LEDGER_STATUSES =
            Set.of("active", "blocked", "pending", "done", "superseded");

    public static final Map<String, Object> EPISODE_V2_SCHEMA_MAP = buildEpisodeV2Schema();

    private CompressionModels() {
    }

    public enum VerificationStatus {
        VERIFIED("verified"),
        REPAIRED("repaired"),
        NEEDS_RETRY("needs_retry"),
        FALLBACK_EXTRACTIVE("fallback_extractive");

        private final String dbValue;

        VerificationStatus(String dbValue) {
            this.dbValue = dbValue;
        }

        public String dbValue() {
            return dbValue;
        }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record LedgerItem(
            String kind,
            String id,
            String subject,
            String text,
            String status,
            @JsonProperty("supersedes_id") String supersedesId,
            @JsonProperty("evidence_ref") String evidenceRef,
            @JsonProperty("verbatim_spans") List<String> verbatimSpans) {

        public LedgerItem {
            verbatimSpans = verbatimSpans == null ? List.of() : List.copyOf(verbatimSpans);
        }

        public LedgerItem withStatus(String newStatus) {
            return new LedgerItem(kind, id, subject, text, newStatus, supersedesId, evidenceRef, verbatimSpans);
        }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record LedgerPatch(
            String kind,
            String op,
            String id,
            String subject,
            String text,
            String status,
            @JsonProperty("supersedes_id") String supersedesId,
            @JsonProperty("evidence_ref") String evidenceRef,
            @JsonProperty("verbatim_spans") List<String> verbatimSpans) {

        public LedgerPatch {
            verbatimSpans = verbatimSpans == null ? List.of() : List.copyOf(verbatimSpans);
        }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record SideEffectRecord(
            @JsonProperty("protocol_tool_call_id") String protocolToolCallId,
            @JsonProperty("function_name") String functionName,
            String status,
            @JsonProperty("error_code") String errorCode,
            @JsonProperty("approval_decision") String approvalDecision,
            @JsonProperty("side_effect_level") String sideEffectLevel,
            @JsonProperty("idempotency_key") String idempotencyKey) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record WorkingStateLedger(
            @JsonProperty("covered_through_sequence") long coveredThroughSequence,
            List<LedgerItem> items,
            @JsonProperty("side_effects") List<SideEffectRecord> sideEffects) {

        public WorkingStateLedger {
            items = items == null ? List.of() : List.copyOf(items);
            sideEffects = sideEffects == null ? List.of() : List.copyOf(sideEffects);
        }

        public static WorkingStateLedger empty() {
            return new WorkingStateLedger(0L, List.of(), List.of());
        }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record EpisodeFact(
            String fact,
            String subject,
            @JsonProperty("scope_hint") String scopeHint,
            @JsonProperty("evidence_ref") String evidenceRef,
            @JsonProperty("verbatim_spans") List<String> verbatimSpans) {

        public EpisodeFact {
            verbatimSpans = verbatimSpans == null ? List.of() : List.copyOf(verbatimSpans);
        }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record ProtocolToolRecord(
            @JsonProperty("protocol_tool_call_id") String protocolToolCallId,
            @JsonProperty("function_name") String functionName,
            String status,
            @JsonProperty("error_code") String errorCode) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record EpisodePayload(
            String summary,
            List<EpisodeFact> facts,
            @JsonProperty("tool_index") List<ProtocolToolRecord> toolIndex,
            @JsonProperty("evidence_refs") List<String> evidenceRefs) {

        public EpisodePayload {
            summary = summary == null ? "" : summary;
            facts = facts == null ? List.of() : List.copyOf(facts);
            toolIndex = toolIndex == null ? List.of() : List.copyOf(toolIndex);
            evidenceRefs = evidenceRefs == null ? List.of() : List.copyOf(evidenceRefs);
        }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record EpisodeResponse(
            String summary,
            List<EpisodeFact> facts,
            @JsonProperty("ledger_patches") List<LedgerPatch> ledgerPatches,
            @JsonProperty("evidence_refs") List<String> evidenceRefs) {

        public EpisodeResponse {
            summary = summary == null ? "" : summary;
            facts = facts == null ? List.of() : List.copyOf(facts);
            ledgerPatches = ledgerPatches == null ? List.of() : List.copyOf(ledgerPatches);
            evidenceRefs = evidenceRefs == null ? List.of() : List.copyOf(evidenceRefs);
        }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record MidRunEpisode(
            int level,
            @JsonProperty("start_round") int startRound,
            @JsonProperty("end_round") int endRound,
            EpisodePayload payload,
            @JsonProperty("verification_status") String verificationStatus) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record MidRunCompressionState(
            @JsonProperty("compacted_through_round") int compactedThroughRound,
            WorkingStateLedger ledger,
            @JsonProperty("active_episodes") List<MidRunEpisode> activeEpisodes) {

        public MidRunCompressionState {
            ledger = ledger == null ? WorkingStateLedger.empty() : ledger;
            activeEpisodes = activeEpisodes == null ? List.of() : List.copyOf(activeEpisodes);
        }

        public static MidRunCompressionState empty() {
            return new MidRunCompressionState(0, WorkingStateLedger.empty(), List.of());
        }
    }

    public record VerificationResult(
            VerificationStatus status,
            EpisodeResponse cleanedResponse,
            List<String> mismatchedSpans,
            int rejectedCount,
            boolean hasCriticalViolation) {

        public VerificationResult {
            mismatchedSpans = mismatchedSpans == null ? List.of() : List.copyOf(mismatchedSpans);
        }
    }

    /** 确定性归并 Ledger Patch 与协议级写操作台账。 */
    public static WorkingStateLedger applyPatches(
            WorkingStateLedger current,
            List<LedgerPatch> patches,
            List<SideEffectRecord> sideEffects) {
        long covered = current != null ? current.coveredThroughSequence() : 0L;
        return applyPatches(current, covered, patches, sideEffects);
    }

    /** 确定性归并 Ledger Patch、覆盖序号与协议级写操作台账。 */
    public static WorkingStateLedger applyPatches(
            WorkingStateLedger current,
            long coveredThroughSequence,
            List<LedgerPatch> patches,
            List<SideEffectRecord> sideEffects) {
        Map<String, LedgerItem> itemMap = new LinkedHashMap<>();
        Map<String, SideEffectRecord> sideEffectMap = new LinkedHashMap<>();
        if (current != null) {
            for (LedgerItem item : current.items()) {
                if (item != null && !isBlank(item.id())) {
                    itemMap.put(item.id(), item);
                }
            }
            for (SideEffectRecord se : current.sideEffects()) {
                if (se != null && !isBlank(se.protocolToolCallId())) {
                    sideEffectMap.put(se.protocolToolCallId(), se);
                }
            }
        }
        if (patches != null) {
            for (LedgerPatch patch : patches) {
                applySinglePatch(itemMap, patch);
            }
        }
        if (sideEffects != null) {
            for (SideEffectRecord se : sideEffects) {
                if (se != null && !isBlank(se.protocolToolCallId())) {
                    sideEffectMap.put(se.protocolToolCallId(), se);
                }
            }
        }
        long nextSeq = Math.max(coveredThroughSequence, current != null ? current.coveredThroughSequence() : 0L);
        return new WorkingStateLedger(nextSeq, new ArrayList<>(itemMap.values()), new ArrayList<>(sideEffectMap.values()));
    }

    private static void applySinglePatch(Map<String, LedgerItem> itemMap, LedgerPatch patch) {
        if (patch == null || isBlank(patch.id()) || isBlank(patch.op())) {
            return;
        }
        String op = patch.op();
        if ("close".equals(op)) {
            LedgerItem existing = itemMap.get(patch.id());
            if (existing != null) {
                itemMap.put(patch.id(), existing.withStatus("done"));
            } else {
                itemMap.put(patch.id(), toLedgerItem(patch, "done"));
            }
            return;
        }
        if ("supersede".equals(op) && !isBlank(patch.supersedesId())) {
            LedgerItem old = itemMap.get(patch.supersedesId());
            if (old != null) {
                itemMap.put(old.id(), old.withStatus("superseded"));
            }
        } else if (!isBlank(patch.supersedesId())) {
            LedgerItem old = itemMap.get(patch.supersedesId());
            if (old != null) {
                itemMap.put(old.id(), old.withStatus("superseded"));
            }
        }
        String status = isBlank(patch.status()) ? "active" : patch.status();
        itemMap.put(patch.id(), toLedgerItem(patch, status));
    }

    private static LedgerItem toLedgerItem(LedgerPatch patch, String status) {
        return new LedgerItem(
                patch.kind(), patch.id(), patch.subject(), patch.text(), status,
                patch.supersedesId(), patch.evidenceRef(), patch.verbatimSpans());
    }

    /** 确定性渲染跨轮次 `<working_state_ledger>` 与 `<context_episodes>`。 */
    public static String renderReferenceContext(
            WorkingStateLedger ledger, List<SessionContextEpisodeEntity> episodes) {
        StringBuilder sb = new StringBuilder();
        if (ledger != null && (!ledger.items().isEmpty() || !ledger.sideEffects().isEmpty())) {
            appendLedgerXml(sb, ledger);
        }
        if (episodes != null && !episodes.isEmpty()) {
            StringBuilder epBody = new StringBuilder();
            for (int i = 0; i < episodes.size(); i++) {
                if (i > 0) {
                    epBody.append("\n");
                }
                appendPersistedEpisode(epBody, episodes.get(i));
            }
            String wrapped = PromptBoundarySanitizer.wrapTag(
                    PromptBoundarySanitizer.CONTEXT_EPISODES_TAG, epBody.toString());
            if (!wrapped.isEmpty()) {
                if (!sb.isEmpty()) {
                    sb.append("\n\n");
                }
                sb.append(wrapped);
            }
        }
        return sb.toString();
    }

    /** 确定性渲染 Run 内 `<working_state_ledger>` 与执行态分块列表。 */
    public static String renderMidRunSummary(WorkingStateLedger ledger, List<EpisodePayload> episodes) {
        List<MidRunEpisode> wrapped = new ArrayList<>();
        if (episodes != null) {
            for (int i = 0; i < episodes.size(); i++) {
                wrapped.add(new MidRunEpisode(0, i + 1, i + 1, episodes.get(i), VerificationStatus.VERIFIED.dbValue()));
            }
        }
        return renderMidRunEpisodes(ledger, wrapped);
    }

    public static String renderMidRunEpisodes(WorkingStateLedger ledger, List<MidRunEpisode> episodes) {
        StringBuilder sb = new StringBuilder();
        if (ledger != null && (!ledger.items().isEmpty() || !ledger.sideEffects().isEmpty())) {
            appendLedgerXml(sb, ledger);
        }
        if (episodes != null && !episodes.isEmpty()) {
            StringBuilder epBody = new StringBuilder();
            for (int i = 0; i < episodes.size(); i++) {
                if (i > 0) {
                    epBody.append("\n");
                }
                MidRunEpisode ep = episodes.get(i);
                String levelLabel = ep.level() == 1 ? "L1 阶段分块" : "L0 执行分块";
                epBody.append("[").append(levelLabel).append(" | round:")
                        .append(ep.startRound()).append("..").append(ep.endRound()).append("]\n");
                appendEpisodePayloadBody(epBody, ep.payload());
            }
            String wrapped = PromptBoundarySanitizer.wrapTag(
                    PromptBoundarySanitizer.CONTEXT_EPISODES_TAG, epBody.toString());
            if (!wrapped.isEmpty()) {
                if (!sb.isEmpty()) {
                    sb.append("\n\n");
                }
                sb.append(wrapped);
            }
        }
        return sb.toString();
    }

    private static void appendLedgerXml(StringBuilder sb, WorkingStateLedger ledger) {
        StringBuilder body = new StringBuilder();
        appendLedgerSideEffects(body, ledger.sideEffects());
        List<LedgerItem> gates = new ArrayList<>();
        List<LedgerItem> others = new ArrayList<>();
        for (LedgerItem item : ledger.items()) {
            if (!"superseded".equals(item.status())) {
                ("gate".equals(item.kind()) ? gates : others).add(item);
            }
        }
        appendLedgerGates(body, gates);
        appendLedgerOthers(body, others);
        String sanitized = PromptBoundarySanitizer.sanitizeTagContent(
                PromptBoundarySanitizer.WORKING_STATE_LEDGER_TAG, body.toString());
        sb.append("<").append(PromptBoundarySanitizer.WORKING_STATE_LEDGER_TAG)
                .append(" covered_through_seq=\"").append(ledger.coveredThroughSequence()).append("\">\n");
        if (!sanitized.isEmpty()) {
            sb.append(sanitized).append("\n");
        }
        sb.append("</").append(PromptBoundarySanitizer.WORKING_STATE_LEDGER_TAG).append(">");
    }

    private static void appendLedgerSideEffects(StringBuilder sb, List<SideEffectRecord> sideEffects) {
        if (sideEffects.isEmpty()) {
            return;
        }
        sb.append("[已执行/被拒写操作台账（协议记录）]\n");
        for (SideEffectRecord se : sideEffects) {
            sb.append("- (tool_call_id:").append(se.protocolToolCallId())
                    .append(" | ").append(se.functionName())
                    .append(" | status=").append(se.status());
            if (!isBlank(se.approvalDecision())) {
                sb.append(" | approval=").append(se.approvalDecision());
            }
            if (!isBlank(se.errorCode())) {
                sb.append(" | error=").append(se.errorCode());
            }
            if (!isBlank(se.idempotencyKey())) {
                sb.append(" | idempotency=").append(se.idempotencyKey());
            }
            sb.append(")\n");
        }
    }

    private static void appendLedgerGates(StringBuilder sb, List<LedgerItem> gates) {
        if (gates.isEmpty()) {
            return;
        }
        sb.append("[合规门禁状态]\n");
        for (LedgerItem g : gates) {
            sb.append("- [").append(g.status()).append("] ");
            if (!isBlank(g.subject())) {
                sb.append(g.subject()).append(": ");
            }
            sb.append(g.text());
            appendSpansAndEvidence(sb, g.verbatimSpans(), g.evidenceRef());
            sb.append("\n");
        }
    }

    private static void appendLedgerOthers(StringBuilder sb, List<LedgerItem> others) {
        if (others.isEmpty()) {
            return;
        }
        sb.append("[目标 / 约束 / 有效决策 / 待办]\n");
        for (LedgerItem item : others) {
            sb.append("- (").append(item.kind()).append(" | ").append(item.id());
            if (!isBlank(item.supersedesId())) {
                sb.append(", 覆盖 ").append(item.supersedesId());
            }
            if (!"active".equals(item.status())) {
                sb.append(", ").append(item.status());
            }
            sb.append(") ");
            if (!isBlank(item.subject())) {
                sb.append(item.subject()).append(": ");
            }
            sb.append(item.text());
            appendSpansAndEvidence(sb, item.verbatimSpans(), item.evidenceRef());
            sb.append("\n");
        }
    }

    private static void appendPersistedEpisode(StringBuilder sb, SessionContextEpisodeEntity entity) {
        if (entity == null) {
            return;
        }
        int level = entity.getLevel() != null ? entity.getLevel() : 0;
        String label = level == 1 ? "L1 阶段分块" : "L0 对话分块";
        sb.append("[").append(label).append(" | id:").append(entity.getId())
                .append(" | seq:").append(entity.getStartSeq()).append("..").append(entity.getEndSeq());
        if (entity.getChildEpisodeIds() != null && !entity.getChildEpisodeIds().isEmpty()) {
            sb.append(" | 子块: ").append(String.join(",", entity.getChildEpisodeIds()));
        }
        sb.append("]\n");
        EpisodePayload payload = fromEpisodePayloadJson(entity.getPayloadJson());
        appendEpisodePayloadBody(sb, payload);
    }

    private static void appendEpisodePayloadBody(StringBuilder sb, EpisodePayload payload) {
        if (payload == null) {
            return;
        }
        if (!isBlank(payload.summary())) {
            sb.append("摘要：").append(payload.summary().strip()).append("\n");
        }
        for (EpisodeFact f : payload.facts()) {
            sb.append("- ");
            if (!isBlank(f.subject()) || !isBlank(f.scopeHint())) {
                sb.append("[");
                if (!isBlank(f.subject())) {
                    sb.append("主体: ").append(f.subject());
                }
                if (!isBlank(f.scopeHint())) {
                    if (!isBlank(f.subject())) {
                        sb.append(" | ");
                    }
                    sb.append("口径: ").append(f.scopeHint());
                }
                sb.append("] ");
            }
            sb.append(f.fact());
            appendSpansAndEvidence(sb, f.verbatimSpans(), f.evidenceRef());
            sb.append("\n");
        }
        if (!payload.toolIndex().isEmpty()) {
            sb.append("协议工具调用索引：");
            for (int i = 0; i < payload.toolIndex().size(); i++) {
                ProtocolToolRecord t = payload.toolIndex().get(i);
                if (i > 0) {
                    sb.append("; ");
                }
                sb.append("tool_call_id: ").append(t.protocolToolCallId())
                        .append(" (").append(t.functionName()).append(", ").append(t.status());
                if (!isBlank(t.errorCode())) {
                    sb.append(", error=").append(t.errorCode());
                }
                sb.append(")");
            }
            sb.append("\n");
        }
    }

    private static void appendSpansAndEvidence(StringBuilder sb, List<String> spans, String evidenceRef) {
        if (spans != null && !spans.isEmpty()) {
            sb.append(" [原文: ");
            for (int i = 0; i < spans.size(); i++) {
                if (i > 0) {
                    sb.append(", ");
                }
                sb.append("\"").append(spans.get(i)).append("\"");
            }
            sb.append("]");
        }
        if (!isBlank(evidenceRef)) {
            sb.append(" [证据: ").append(evidenceRef).append("]");
        }
    }

    public static JsonNode toJsonNode(Object value) {
        return JSON_MAPPER.valueToTree(value);
    }

    public static WorkingStateLedger fromLedgerJson(JsonNode node) {
        if (node == null || node.isNull()) {
            return WorkingStateLedger.empty();
        }
        try {
            WorkingStateLedger parsed = JSON_MAPPER.treeToValue(node, WorkingStateLedger.class);
            return parsed != null ? parsed : WorkingStateLedger.empty();
        } catch (Exception e) {
            return WorkingStateLedger.empty();
        }
    }

    public static EpisodePayload fromEpisodePayloadJson(JsonNode node) {
        if (node == null || node.isNull()) {
            return new EpisodePayload("", List.of(), List.of(), List.of());
        }
        try {
            EpisodePayload parsed = JSON_MAPPER.treeToValue(node, EpisodePayload.class);
            return parsed != null ? parsed : new EpisodePayload("", List.of(), List.of(), List.of());
        } catch (Exception e) {
            return new EpisodePayload("", List.of(), List.of(), List.of());
        }
    }

    public static EpisodeResponse parseEpisodeResponse(String rawJson) {
        if (isBlank(rawJson)) {
            return null;
        }
        String trimmed = rawJson.strip();
        if (trimmed.startsWith("```")) {
            int firstNl = trimmed.indexOf('\n');
            int lastFence = trimmed.lastIndexOf("```");
            if (firstNl > 0 && lastFence > firstNl) {
                trimmed = trimmed.substring(firstNl + 1, lastFence).strip();
            }
        }
        try {
            return JSON_MAPPER.readValue(trimmed, EpisodeResponse.class);
        } catch (Exception e) {
            return null;
        }
    }

    private static Map<String, Object> buildEpisodeV2Schema() {
        Map<String, Object> stringType = Map.of("type", "string");
        Map<String, Object> nullableString = Map.of("type", List.of("string", "null"));
        Map<String, Object> stringArray = Map.of("type", "array", "items", stringType);

        Map<String, Object> factProps = new LinkedHashMap<>();
        factProps.put("fact", stringType);
        factProps.put("subject", nullableString);
        factProps.put("scope_hint", nullableString);
        factProps.put("evidence_ref", stringType);
        factProps.put("verbatim_spans", stringArray);

        Map<String, Object> factItem = new LinkedHashMap<>();
        factItem.put("type", "object");
        factItem.put("additionalProperties", false);
        factItem.put("required", List.of("fact", "subject", "scope_hint", "evidence_ref", "verbatim_spans"));
        factItem.put("properties", Map.copyOf(factProps));

        Map<String, Object> patchProps = new LinkedHashMap<>();
        patchProps.put("kind", Map.of("type", "string", "enum", List.of("goal", "constraint", "decision", "todo", "gate")));
        patchProps.put("op", Map.of("type", "string", "enum", List.of("upsert", "supersede", "close")));
        patchProps.put("id", stringType);
        patchProps.put("subject", nullableString);
        patchProps.put("text", stringType);
        patchProps.put("status", Map.of("type", "string", "enum", List.of("active", "blocked", "pending", "done", "superseded")));
        patchProps.put("supersedes_id", nullableString);
        patchProps.put("evidence_ref", stringType);
        patchProps.put("verbatim_spans", stringArray);

        Map<String, Object> patchItem = new LinkedHashMap<>();
        patchItem.put("type", "object");
        patchItem.put("additionalProperties", false);
        patchItem.put("required", List.of(
                "kind", "op", "id", "subject", "text", "status", "supersedes_id", "evidence_ref", "verbatim_spans"));
        patchItem.put("properties", Map.copyOf(patchProps));

        Map<String, Object> rootProps = new LinkedHashMap<>();
        rootProps.put("summary", stringType);
        rootProps.put("facts", Map.of("type", "array", "items", Map.copyOf(factItem)));
        rootProps.put("ledger_patches", Map.of("type", "array", "items", Map.copyOf(patchItem)));
        rootProps.put("evidence_refs", stringArray);

        Map<String, Object> root = new LinkedHashMap<>();
        root.put("type", "object");
        root.put("additionalProperties", false);
        root.put("required", List.of("summary", "facts", "ledger_patches", "evidence_refs"));
        root.put("properties", Map.copyOf(rootProps));
        return Map.copyOf(root);
    }

    private static boolean isBlank(String s) {
        return s == null || s.isBlank();
    }
}
