package com.athena.run.worker.compression;

import static org.assertj.core.api.Assertions.assertThat;

import com.athena.config.properties.StorageProperties;
import com.athena.file.service.SessionFileService;
import com.athena.run.RunIntegrationTestSupport;
import com.athena.run.enums.RunStatus;
import com.athena.run.enums.RunToolCallStatus;
import com.athena.run.enums.ToolKind;
import com.athena.run.worker.compression.ToolOutputIngressSupport.OffloadResult;
import com.athena.security.enums.UserRole;
import com.athena.storage.ObjectStorageService;
import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.junit.jupiter.api.Test;

class ToolOutputIngressSupportTest {

    @Test
    void maskPiiMasksPhoneEmailIdCardAndBankCardWhenEnabled() {
        String raw =
                "候选人张三，手机 13812345678，邮箱 zhangsan@example.com，"
                        + "身份证 110101199001011234，银行卡 6222021234567890123，编号 CAND-001";

        String masked = ToolOutputIngressSupport.maskPii(raw, true);

        assertThat(masked).doesNotContain("13812345678");
        assertThat(masked).contains("138****5678");
        assertThat(masked).doesNotContain("zhangsan@example.com");
        assertThat(masked).contains("z***@example.com");
        assertThat(masked).doesNotContain("110101199001011234");
        assertThat(masked).contains("110101********1234");
        assertThat(masked).doesNotContain("6222021234567890123");
        assertThat(masked).contains("6222****0123");
        assertThat(masked).contains("CAND-001");

        // 关闭开关时原样返回
        assertThat(ToolOutputIngressSupport.maskPii(raw, false)).isEqualTo(raw);
    }

    @Test
    void safePrefixAndSuffixNeverSplitUtf16SurrogatePairs() {
        String emoji = "\uD83D\uDE80"; // 🚀 (2 chars)
        String text = "AB" + emoji + "CD" + emoji + "EF";

        // 切点落在 high surrogate 上时回退 1 位
        String prefix = ToolOutputIngressSupport.safePrefix(text, 3);
        assertThat(prefix).isEqualTo("AB");
        assertThat(Character.isHighSurrogate(prefix.charAt(prefix.length() - 1))).isFalse();

        // 切点落在 low surrogate 上时前进 1 位
        String suffix = ToolOutputIngressSupport.safeSuffix(text, 3);
        assertThat(suffix).isEqualTo("EF");
        assertThat(Character.isLowSurrogate(suffix.charAt(0))).isFalse();
    }

    @Test
    void truncateJsonArrayPreservesHeadTailAndAllOmittedPrimaryKeys() {
        StringBuilder sb = new StringBuilder("{\"status\":\"ok\",\"total\":20,\"candidates\":[");
        for (int i = 1; i <= 20; i++) {
            if (i > 1) {
                sb.append(",");
            }
            sb.append("{\"candidate_id\":\"CAND-").append(String.format("%03d", i))
                    .append("\",\"name\":\"候选人").append(i)
                    .append("\",\"notes\":\"").append("详细面试评价与项目经历".repeat(12)).append("\"}");
        }
        sb.append("]}");
        String raw = sb.toString();

        OffloadResult offload =
                new OffloadResult("sf_01", "tool_output_tc_list.json", List.of("candidate_id", "name", "notes"), 20);
        String out = ToolOutputIngressSupport.truncateForContext("tc_list", raw, 1200, true, offload);

        assertThat(out).contains("JSON 数组已截断");
        assertThat(out).contains("总条数=20");
        assertThat(out).contains("CAND-001");
        assertThat(out).contains("CAND-020");
        // 中间省略的所有主键都应保留
        for (int i = 2; i <= 19; i++) {
            assertThat(out).contains("CAND-" + String.format("%03d", i));
        }
        assertThat(out).contains("禁止基于截断样本直接估算或统计总数");
        assertThat(out).contains("file_id=sf_01");
        assertThat(out).contains("get_tool_call_result(tool_call_id=\"tc_list\")");
    }

    @Test
    void truncateMarkdownTablePreservesHeaderAndOmittedFirstColumnKeys() {
        StringBuilder sb = new StringBuilder("| candidate_id | stage | summary |\n| --- | --- | --- |\n");
        for (int i = 1; i <= 25; i++) {
            sb.append("| CAND-").append(String.format("%03d", i))
                    .append(" | 终面 | ").append("结构化技术面试反馈记录".repeat(8)).append(" |\n");
        }
        String out = ToolOutputIngressSupport.truncateForContext("tc_md", sb.toString(), 1200, true);

        assertThat(out).contains("Markdown 表格已截断");
        assertThat(out).contains("| candidate_id | stage | summary |");
        assertThat(out).contains("| --- | --- | --- |");
        assertThat(out).contains("CAND-001");
        assertThat(out).contains("CAND-025");
        assertThat(out).contains("省略首列主键");
        assertThat(out).contains("CAND-012");
    }

    @Test
    void truncateLogOutputPreservesHeadErrorContextAndTail() {
        StringBuilder sb = new StringBuilder();
        for (int i = 1; i <= 80; i++) {
            if (i == 40) {
                sb.append("2026-12-12 10:00:40 ERROR ats_offer_gate_failed code=BG_PENDING_01\n");
            } else {
                sb.append("2026-12-12 10:00:").append(String.format("%02d", i % 60))
                        .append(" INFO worker heartbeat line_").append(i)
                        .append(" payload=").append("X".repeat(40)).append("\n");
            }
        }
        String out = ToolOutputIngressSupport.truncateForContext("tc_log", sb.toString(), 4000, true);

        assertThat(out).contains("日志/堆栈已截断");
        assertThat(out).contains("line_1");
        assertThat(out).contains("line_15");
        assertThat(out).contains("BG_PENDING_01");
        assertThat(out).contains("line_66");
        assertThat(out).contains("line_80");
        assertThat(out).contains("get_tool_call_result(tool_call_id=\"tc_log\")");
    }

    @Test
    void offloadReturnsEmptyWhenSandboxDisabledOrPayloadBelowThreshold() {
        OffloadResult disabled = ToolOutputIngressSupport.tryOffloadStructuredList(
                null, "ses_1", "usr_1", "tc_1", "[{\"id\":1},{\"id\":2}]", 500, false);
        assertThat(disabled.isPresent()).isFalse();

        OffloadResult shortPayload = ToolOutputIngressSupport.tryOffloadStructuredList(
                null, "ses_1", "usr_1", "tc_1", "[{\"id\":1},{\"id\":2}]", 4000, true);
        assertThat(shortPayload.isPresent()).isFalse();
    }

    @Test
    void offloadPersistsStructuredListViaSessionFileServiceWhenSandboxEnabled() throws Exception {
        RunIntegrationTestSupport.withIsolatedPg(
                "run_ingress_offload",
                ctx -> {
                    Instant now = ctx.clock().instant();
                    RunIntegrationTestSupport.seedUser(ctx.jdbc(), "usr_1", UserRole.MEMBER, now);
                    RunIntegrationTestSupport.seedSession(ctx.jdbc(), "ses_off_1", "usr_1", null, now);
                    RunIntegrationTestSupport.seedRun(
                            ctx.transactionTemplate(), ctx.jdbc(), "run_off_1", "ses_off_1", "usr_1",
                            RunStatus.RUNNING, now);
                    RunIntegrationTestSupport.seedToolCall(
                            ctx.jdbc(), "rtcall_off_1", "run_off_1", "ses_off_1", "tc_off_1",
                            1L, 0L, "mcp_ats", ToolKind.MCP.value(), "ats_list_candidates",
                            RunToolCallStatus.COMPLETED.value(), null, null, null, null, now);

                    Map<String, byte[]> store = new ConcurrentHashMap<>();
                    ObjectStorageService inMemStorage = new ObjectStorageService(StorageProperties.defaults()) {
                        @Override
                        public void putBytes(String key, byte[] content, String contentType) {
                            validateKey(key);
                            store.put(key, content.clone());
                        }

                        @Override
                        public InputStream getStream(String key) {
                            return new ByteArrayInputStream(store.getOrDefault(key, new byte[0]));
                        }

                        @Override
                        public void delete(String key) {
                            store.remove(key);
                        }
                    };
                    SessionFileService fileService = new SessionFileService(
                            ctx.sessionFileMapper(), ctx.sessionMapper(), inMemStorage,
                            ctx.transactionTemplate(), ctx.clock());

                    StringBuilder sb = new StringBuilder("[");
                    for (int i = 1; i <= 25; i++) {
                        if (i > 1) {
                            sb.append(",");
                        }
                        sb.append("{\"candidate_id\":\"CAND-").append(String.format("%03d", i))
                                .append("\",\"notes\":\"").append("详细记录".repeat(30)).append("\"}");
                    }
                    sb.append("]");
                    String raw = sb.toString();

                    OffloadResult offloaded = ToolOutputIngressSupport.tryOffloadStructuredList(
                            fileService, "ses_off_1", "usr_1", "rtcall_off_1", raw, 1000, true);

                    assertThat(offloaded.isPresent()).isTrue();
                    assertThat(offloaded.filename()).isEqualTo("tool_output_rtcall_off_1.json");
                    assertThat(offloaded.rowCount()).isEqualTo(25);
                    assertThat(offloaded.columns()).contains("candidate_id", "notes");
                    assertThat(ctx.sessionFileMapper().selectById(offloaded.fileId())).isNotNull();
                    assertThat(store).isNotEmpty();

                    String truncated = ToolOutputIngressSupport.truncateForContext(
                            "tc_off_1", raw, 1000, true, offloaded);
                    assertThat(truncated).contains("file_id=" + offloaded.fileId());
                    assertThat(truncated).contains("tool_output_rtcall_off_1.json");
                });
    }

    @Test
    void truncateLargeJsonArrayAndTableCapOmittedKeysAndTotalLength() {
        StringBuilder json = new StringBuilder("[");
        StringBuilder md = new StringBuilder("| candidate_id | stage | summary |\n| --- | --- | --- |\n");
        for (int i = 1; i <= 500; i++) {
            if (i > 1) {
                json.append(",");
            }
            String id = "CAND-" + String.format("%04d", i);
            json.append("{\"candidate_id\":\"").append(id).append("\",\"notes\":\"详细面试记录\"}");
            md.append("| ").append(id).append(" | 终面 | 结构化面试反馈 |\n");
        }
        json.append("]");

        String jsonOut = ToolOutputIngressSupport.truncateForContext("tc_big_json", json.toString(), 1000, true);
        assertThat(jsonOut.length()).isLessThanOrEqualTo(1000);
        assertThat(jsonOut).contains("已省略");

        String mdOut = ToolOutputIngressSupport.truncateForContext("tc_big_md", md.toString(), 1000, true);
        assertThat(mdOut.length()).isLessThanOrEqualTo(1000);
        assertThat(mdOut).contains("已省略");
    }

    @Test
    void ingestForContextMatchesStructuredTruncationWithoutOffload() {
        StringBuilder raw = new StringBuilder("{\"status\":\"ok\",\"candidates\":[");
        for (int i = 1; i <= 30; i++) {
            if (i > 1) {
                raw.append(',');
            }
            raw.append("{\"candidate_id\":\"CAND-").append(String.format("%03d", i))
                    .append("\",\"notes\":\"").append("详细背景".repeat(12)).append("\"}");
        }
        raw.append("]}");

        String expected = ToolOutputIngressSupport.truncateForContext(
                "tc_ingest", raw.toString(), 1200, true);
        ToolOutputIngressSupport.IngestResult result = ToolOutputIngressSupport.ingestForContext(
                null, "ses_1", "usr_1", "rtcall_1", "tc_ingest",
                raw.toString(), 1200, true, false);

        assertThat(result.content()).isEqualTo(expected);
        assertThat(result.offload().isPresent()).isFalse();
    }

    @Test
    void truncateMultiArrayJsonObjectReportsAllTopLevelArrayCounts() {
        StringBuilder sb = new StringBuilder("{\"status\":\"ok\",\"requisitions\":[");
        for (int i = 1; i <= 14; i++) {
            if (i > 1) {
                sb.append(',');
            }
            sb.append("{\"requisition_id\":\"REQ-2026-").append(String.format("%03d", i))
                    .append("\",\"title\":\"岗位").append(i).append("\"}");
        }
        sb.append("],\"applications\":[");
        for (int i = 1; i <= 62; i++) {
            if (i > 1) {
                sb.append(',');
            }
            sb.append("{\"application_id\":\"APP-2026-").append(String.format("%03d", i))
                    .append("\",\"summary\":\"").append("投递详情".repeat(15)).append("\"}");
        }
        sb.append("]}");

        String out = ToolOutputIngressSupport.truncateForContext("tc_snap", sb.toString(), 1200, true);

        assertThat(out).contains("各数组字段条数: {requisitions=14, applications=62}");
    }
}
