package com.athena.run.worker.compression;

import static org.assertj.core.api.Assertions.assertThat;

import com.athena.run.worker.compression.CompressionModels.EpisodeFact;
import com.athena.run.worker.compression.CompressionModels.EpisodePayload;
import com.athena.run.worker.compression.CompressionModels.EpisodeResponse;
import com.athena.run.worker.compression.CompressionModels.LedgerPatch;
import com.athena.run.worker.compression.CompressionModels.ProtocolToolRecord;
import com.athena.run.worker.compression.CompressionModels.VerificationResult;
import com.athena.run.worker.compression.CompressionModels.VerificationStatus;
import com.athena.run.worker.compression.VerbatimSpanVerifier.SourceTurn;
import com.athena.run.worker.compression.VerbatimSpanVerifier.VerificationInput;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

class VerbatimSpanVerifierTest {

    @Test
    void verifiedWhenAllRefsAndSpansMatchSameRecordUnit() {
        String jsonTable =
                "[{\"candidate_id\":\"CAND-001\",\"salary\":\"35k\",\"status\":\"passed\"},"
                        + "{\"candidate_id\":\"CAND-002\",\"salary\":\"50k\",\"status\":\"rejected\"}]";
        VerificationInput input = new VerificationInput(
                0,
                Set.of("tool_call_id:tc_1"),
                Map.of("tool_call_id:tc_1", jsonTable),
                Set.of(),
                Set.of());
        EpisodeResponse candidate = new EpisodeResponse(
                "候选人筛选结果",
                List.of(new EpisodeFact(
                        "CAND-001 期望薪资 35k 已通过",
                        "CAND-001",
                        "期望薪资",
                        "tool_call_id:tc_1",
                        List.of("CAND-001", "35k"))),
                List.of(new LedgerPatch(
                        "decision", "upsert", "D1", "CAND-001", "通过初筛", "active",
                        null, "tool_call_id:tc_1", List.of("CAND-001", "passed"))),
                List.of("tool_call_id:tc_1"));

        VerificationResult result = VerbatimSpanVerifier.verify(candidate, input);

        assertThat(result.status()).isEqualTo(VerificationStatus.VERIFIED);
        assertThat(result.rejectedCount()).isZero();
        assertThat(result.hasCriticalViolation()).isFalse();
        assertThat(result.cleanedResponse().facts()).hasSize(1);
        assertThat(result.cleanedResponse().ledgerPatches()).hasSize(1);
    }

    @Test
    void rejectsCrossRowContaminationInJsonArrayAndMarkdownTable() {
        String jsonTable =
                "[{\"candidate_id\":\"CAND-001\",\"salary\":\"35k\"},"
                        + "{\"candidate_id\":\"CAND-002\",\"salary\":\"50k\"}]";
        VerificationInput jsonInput = new VerificationInput(
                0, Set.of("tool_call_id:tc_1"), Map.of("tool_call_id:tc_1", jsonTable), Set.of(), Set.of());
        // 串值：把 CAND-002 的 50k 错安到 CAND-001
        EpisodeResponse contaminatedJson = new EpisodeResponse(
                "候选人薪资",
                List.of(new EpisodeFact(
                        "CAND-001 薪资 50k", "CAND-001", null,
                        "tool_call_id:tc_1", List.of("CAND-001", "50k"))),
                List.of(),
                List.of("tool_call_id:tc_1"));

        VerificationResult jsonRes = VerbatimSpanVerifier.verify(contaminatedJson, jsonInput);
        assertThat(jsonRes.status()).isEqualTo(VerificationStatus.NEEDS_RETRY);
        assertThat(jsonRes.hasCriticalViolation()).isTrue();
        assertThat(jsonRes.mismatchedSpans()).anyMatch(s -> s.startsWith("cross_boundary_contamination:"));

        // Markdown 表格跨行串值
        String mdTable = "| candidate_id | score |\n| --- | --- |\n| CAND-001 | 92分 |\n| CAND-002 | 61分 |";
        VerificationInput mdInput = new VerificationInput(
                0, Set.of("tool_call_id:tc_2"), Map.of("tool_call_id:tc_2", mdTable), Set.of(), Set.of());
        EpisodeResponse contaminatedMd = new EpisodeResponse(
                "评分",
                List.of(new EpisodeFact(
                        "CAND-001 评分 61分", "CAND-001", null,
                        "tool_call_id:tc_2", List.of("CAND-001", "61分"))),
                List.of(),
                List.of("tool_call_id:tc_2"));

        VerificationResult mdRes = VerbatimSpanVerifier.verify(contaminatedMd, mdInput);
        assertThat(mdRes.status()).isEqualTo(VerificationStatus.NEEDS_RETRY);
        assertThat(mdRes.hasCriticalViolation()).isTrue();
    }

    @Test
    void rejectsForgedEvidenceRefAndTamperedNumber() {
        VerificationInput input = new VerificationInput(
                0,
                Set.of("tool_call_id:tc_real"),
                Map.of("tool_call_id:tc_real", "Offer OFF-01 薪资 42k"),
                Set.of(),
                Set.of());

        // 1. 伪造 tool_call_id
        EpisodeResponse forgedRef = new EpisodeResponse(
                "摘要",
                List.of(new EpisodeFact("fact", null, null, "tool_call_id:tc_fake", List.of("OFF-01"))),
                List.of(),
                List.of("tool_call_id:tc_fake"));
        VerificationResult forgedRes = VerbatimSpanVerifier.verify(forgedRef, input);
        assertThat(forgedRes.status()).isEqualTo(VerificationStatus.NEEDS_RETRY);
        assertThat(forgedRes.mismatchedSpans()).anyMatch(s -> s.contains("forged_evidence_ref"));

        // 2. 篡改数值 42k -> 45k
        EpisodeResponse tamperedNum = new EpisodeResponse(
                "摘要",
                List.of(new EpisodeFact("薪资 45k", null, null, "tool_call_id:tc_real", List.of("45k"))),
                List.of(),
                List.of("tool_call_id:tc_real"));
        VerificationResult numRes = VerbatimSpanVerifier.verify(tamperedNum, input);
        assertThat(numRes.status()).isEqualTo(VerificationStatus.NEEDS_RETRY);
        assertThat(numRes.mismatchedSpans()).anyMatch(s -> s.contains("non_verbatim_span"));
    }

    @Test
    void repairsMinorSchemaViolationWhenValidFactsRemain() {
        VerificationInput input = new VerificationInput(
                0,
                Set.of("seq:1"),
                Map.of("seq:1", "目标是完成 Q4 校园招聘预算审批。"),
                Set.of(),
                Set.of("G1"));

        // 一条合法 fact + 一条缺少有效 supersedes_id 的 minor patch 违规 -> REPAIRED（局部剔除非法 patch）
        EpisodeResponse mixed = new EpisodeResponse(
                "Q4 校招预算",
                List.of(new EpisodeFact("Q4 校园招聘预算审批", null, null, "seq:1", List.of("Q4 校园招聘预算审批"))),
                List.of(new LedgerPatch(
                        "decision", "supersede", "D2", null, "覆盖不存在的旧决策", "active",
                        "D_NOT_EXISTS", "seq:1", List.of("Q4"))),
                List.of("seq:1"));

        VerificationResult res = VerbatimSpanVerifier.verify(mixed, input);
        assertThat(res.status()).isEqualTo(VerificationStatus.REPAIRED);
        assertThat(res.hasCriticalViolation()).isFalse();
        assertThat(res.cleanedResponse().facts()).hasSize(1);
        assertThat(res.cleanedResponse().ledgerPatches()).isEmpty();
    }

    @Test
    void enforcesL1SpanSubsetOfChildL0VerifiedSpans() {
        VerificationInput l1Input = new VerificationInput(
                1,
                Set.of("episode:ep_1", "episode:ep_2"),
                Map.of(),
                Set.of("CAND-001", "42k", "终面通过"),
                Set.of());

        EpisodeResponse validL1 = new EpisodeResponse(
                "L1 阶段折叠",
                List.of(new EpisodeFact("CAND-001 终面通过", "CAND-001", null, "episode:ep_1", List.of("CAND-001", "终面通过"))),
                List.of(),
                List.of("episode:ep_1"));
        assertThat(VerbatimSpanVerifier.verify(validL1, l1Input).status()).isEqualTo(VerificationStatus.VERIFIED);

        EpisodeResponse forgedL1 = new EpisodeResponse(
                "L1 阶段折叠",
                List.of(new EpisodeFact("新增臆造词", "CAND-001", null, "episode:ep_1", List.of("未在子L0出现"))),
                List.of(),
                List.of("episode:ep_1"));
        VerificationResult badRes = VerbatimSpanVerifier.verify(forgedL1, l1Input);
        assertThat(badRes.status()).isEqualTo(VerificationStatus.NEEDS_RETRY);
        assertThat(badRes.mismatchedSpans()).anyMatch(s -> s.contains("l1_span_not_in_children"));
    }

    @Test
    void buildExtractiveFallbackPreservesSentencesAndFullToolIndex() {
        List<SourceTurn> turns = List.of(
                new SourceTurn("seq:1", "user", "请帮我核对候选人 CAND-001 的 Offer 薪资。注意不要遗漏背调状态。"),
                new SourceTurn("seq:2", "assistant", "已核对完成，背调仍待通过。"));
        List<ProtocolToolRecord> tools = List.of(
                new ProtocolToolRecord("tc_offer_1", "ats_issue_offer", "cancelled", "user_rejected"));

        EpisodePayload fallback = VerbatimSpanVerifier.buildExtractiveFallback(turns, tools);

        assertThat(fallback.summary()).contains("CAND-001");
        assertThat(fallback.facts()).hasSize(2);
        assertThat(fallback.toolIndex()).hasSize(1);
        assertThat(fallback.toolIndex().get(0).protocolToolCallId()).isEqualTo("tc_offer_1");
        assertThat(fallback.evidenceRefs()).contains("seq:1", "seq:2", "tool_call_id:tc_offer_1");
    }

    @Test
    void rejectsCrossRowContaminationInQuotedCsvRows() {
        String csv = "candidate_id,comment,salary\n"
                + "CAND-001,\"架构扎实,沟通清晰\",35k\n"
                + "CAND-002,\"算法突出,经验丰富\",50k\n";
        VerificationInput input = new VerificationInput(
                0, Set.of("tool_call_id:tc_csv"), Map.of("tool_call_id:tc_csv", csv), Set.of(), Set.of());

        EpisodeResponse contaminated = new EpisodeResponse(
                "CSV 串值",
                List.of(new EpisodeFact(
                        "CAND-001 薪资 50k", "CAND-001", null,
                        "tool_call_id:tc_csv", List.of("CAND-001", "50k"))),
                List.of(),
                List.of("tool_call_id:tc_csv"));
        VerificationResult bad = VerbatimSpanVerifier.verify(contaminated, input);
        assertThat(bad.status()).isEqualTo(VerificationStatus.NEEDS_RETRY);
        assertThat(bad.hasCriticalViolation()).isTrue();
        assertThat(bad.mismatchedSpans()).anyMatch(s -> s.startsWith("cross_boundary_contamination:"));

        EpisodeResponse valid = new EpisodeResponse(
                "CSV 正确",
                List.of(new EpisodeFact(
                        "CAND-001 薪资 35k", "CAND-001", null,
                        "tool_call_id:tc_csv", List.of("CAND-001", "35k"))),
                List.of(),
                List.of("tool_call_id:tc_csv"));
        assertThat(VerbatimSpanVerifier.verify(valid, input).status()).isEqualTo(VerificationStatus.VERIFIED);
    }

    @Test
    @SuppressWarnings("unchecked")
    void episodeV2SchemaMapCompliesWithOpenAiStrictJsonSchemaRules() {
        assertStrictObjectSchema(CompressionModels.EPISODE_V2_SCHEMA_MAP, "$");
    }

    @SuppressWarnings("unchecked")
    private static void assertStrictObjectSchema(Map<String, Object> schema, String path) {
        Object type = schema.get("type");
        if ("object".equals(type)) {
            assertThat(schema.get("additionalProperties"))
                    .as("additionalProperties=false required at %s", path)
                    .isEqualTo(Boolean.FALSE);
            Map<String, Object> props = (Map<String, Object>) schema.get("properties");
            List<String> required = (List<String>) schema.get("required");
            assertThat(props).as("properties required at %s", path).isNotNull().isNotEmpty();
            assertThat(required)
                    .as("all property keys must be in required at %s", path)
                    .containsExactlyInAnyOrderElementsOf(props.keySet());
            for (Map.Entry<String, Object> entry : props.entrySet()) {
                assertStrictObjectSchema((Map<String, Object>) entry.getValue(), path + "." + entry.getKey());
            }
        } else if ("array".equals(type)) {
            Map<String, Object> items = (Map<String, Object>) schema.get("items");
            assertThat(items).as("array items required at %s", path).isNotNull();
            assertStrictObjectSchema(items, path + "[]");
        }
    }

    @Test
    void verifiedPrettyPrintedJsonSpansAndStillRejectsCrossRowContamination() {
        String prettyJson = """
                [
                  {
                    "id": "c1",
                    "salary": "35k"
                  },
                  {
                    "id": "c2",
                    "salary": "50k"
                  }
                ]
                """;
        VerificationInput input = new VerificationInput(
                0, Set.of("tool_call_id:tc_pretty"), Map.of("tool_call_id:tc_pretty", prettyJson), Set.of(), Set.of());

        EpisodeResponse valid = new EpisodeResponse(
                "格式化 JSON 合法引文",
                List.of(new EpisodeFact(
                        "c1 薪资 35k", "c1", null,
                        "tool_call_id:tc_pretty", List.of("\"id\": \"c1\"", "\"salary\": \"35k\""))),
                List.of(),
                List.of("tool_call_id:tc_pretty"));
        assertThat(VerbatimSpanVerifier.verify(valid, input).status()).isEqualTo(VerificationStatus.VERIFIED);

        EpisodeResponse crossRow = new EpisodeResponse(
                "格式化 JSON 跨行串值",
                List.of(new EpisodeFact(
                        "c1 薪资 50k", "c1", null,
                        "tool_call_id:tc_pretty", List.of("\"id\": \"c1\"", "\"salary\": \"50k\""))),
                List.of(),
                List.of("tool_call_id:tc_pretty"));
        VerificationResult bad = VerbatimSpanVerifier.verify(crossRow, input);
        assertThat(bad.status()).isEqualTo(VerificationStatus.NEEDS_RETRY);
        assertThat(bad.mismatchedSpans()).anyMatch(s -> s.startsWith("cross_boundary_contamination:"));
    }

    @Test
    void crOnlyCsvWithCrossLineQuotesReturnsVerified() {
        String crOnlyCsv = "candidate_id,comment,salary\r"
                + "CAND-001,\"第一行\r第二行\",35k\r"
                + "CAND-002,\"正常\",50k\r";
        VerificationInput input = new VerificationInput(
                0, Set.of("tool_call_id:tc_cr"), Map.of("tool_call_id:tc_cr", crOnlyCsv), Set.of(), Set.of());

        EpisodeResponse valid = new EpisodeResponse(
                "CR 换行 CSV 跨行引文",
                List.of(new EpisodeFact(
                        "CAND-001 跨行评价", "CAND-001", null,
                        "tool_call_id:tc_cr", List.of("第一行", "第二行"))),
                List.of(),
                List.of("tool_call_id:tc_cr"));
        assertThat(VerbatimSpanVerifier.verify(valid, input).status()).isEqualTo(VerificationStatus.VERIFIED);
    }

    @Test
    void episodePayloadJsonOmitsComputedOffloadableField() {
        EpisodePayload payload = new EpisodePayload(
                "超过八十个字符的摘要文本用于触发 isOffloadable 为 true 的场景，验证该计算属性不会进入序列化 JSON。",
                List.of(new EpisodeFact("fact", "subj", null, "seq:1", List.of("fact"))),
                List.of(new ProtocolToolRecord("tc_1", "tool", "completed", null)),
                List.of("seq:1"));

        assertThat(payload.isOffloadable()).isTrue();
        var jsonNode = CompressionModels.toJsonNode(payload);
        assertThat(jsonNode.has("offloadable")).isFalse();
        assertThat(jsonNode.toString()).doesNotContain("\"offloadable\"");
        assertThat(jsonNode.fieldNames())
                .toIterable()
                .containsExactlyInAnyOrder("summary", "facts", "tool_index", "evidence_refs");
    }
}
