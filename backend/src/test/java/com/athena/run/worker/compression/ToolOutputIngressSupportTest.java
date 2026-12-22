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

    @Test
    void truncateForContextHandlesNullEmptyBoundaryAndMinimumCap() {
        assertThat(ToolOutputIngressSupport.truncateForContext("tc_null", null, 500, true)).isEmpty();
        assertThat(ToolOutputIngressSupport.truncateForContext("tc_empty", "", 500, true)).isEmpty();

        String exact = "A".repeat(500);
        assertThat(ToolOutputIngressSupport.truncateForContext("tc_exact", exact, 500, true))
                .isEqualTo(exact);

        String overByOne = "A".repeat(501);
        String truncated = ToolOutputIngressSupport.truncateForContext("tc_over", overByOne, 500, true);
        assertThat(truncated.length()).isLessThanOrEqualTo(500);
        assertThat(truncated).contains("已省略");

        String longText = "B".repeat(600);
        String minCapped = ToolOutputIngressSupport.truncateForContext("tc_min", longText, 50, true);
        assertThat(minCapped).isNotEmpty();
        assertThat(minCapped.length()).isLessThanOrEqualTo(200);
    }

    @Test
    void truncateJsonArrayWithOversizedSingleElementCapsTotalLength() {
        String raw = "[{\"candidate_id\":\"CAND-001\",\"notes\":\"" + "长文本内容".repeat(200)
                + "\"},{\"candidate_id\":\"CAND-002\",\"notes\":\"tail\"}]";

        String out = ToolOutputIngressSupport.truncateForContext("tc_single_big", raw, 600, true);

        assertThat(out).contains("JSON 数组已截断");
        assertThat(out.length()).isLessThanOrEqualTo(600);
    }

    @Test
    void truncatePlainJsonObjectReportsTopKeysStatusAndArrayCounts() {
        String raw = "{\"status\":\"ok\",\"code\":200,\"tags\":[\"a\"],\"detail\":\""
                + "详情内容".repeat(300) + "\"}";

        String out = ToolOutputIngressSupport.truncateForContext("tc_obj", raw, 800, true);

        assertThat(out).contains("[JSON 对象已截断");
        assertThat(out).contains("顶层键=");
        assertThat(out).contains("关键状态字段:");
        assertThat(out).contains("各数组字段条数: {tags=1}");
        assertThat(out.length()).isLessThanOrEqualTo(800);
    }

    @Test
    void truncateCsvTsvAndFallbackInconsistentCommaText() {
        StringBuilder csv = new StringBuilder("id,city,level\n");
        for (int i = 1; i <= 30; i++) {
            csv.append("CAND-").append(String.format("%03d", i))
                    .append(",\"Beijing, China\",\"\"\"senior\"\" ")
                    .append("详细评价".repeat(8)).append("\"\n");
        }
        String csvOut = ToolOutputIngressSupport.truncateForContext("tc_csv", csv.toString(), 1000, true);
        assertThat(csvOut).contains("CSV 表格已截断");
        assertThat(csvOut).contains("id,city,level");
        assertThat(csvOut).contains("省略首列主键");
        assertThat(csvOut).contains("CAND-015");
        assertThat(csvOut.length()).isLessThanOrEqualTo(1000);

        StringBuilder tsv = new StringBuilder("id\tstage\tnotes\n");
        for (int i = 1; i <= 30; i++) {
            tsv.append("CAND-").append(String.format("%03d", i))
                    .append("\t终面\t").append("面试记录".repeat(12)).append("\n");
        }
        String tsvOut = ToolOutputIngressSupport.truncateForContext("tc_tsv", tsv.toString(), 1000, true);
        assertThat(tsvOut).contains("TSV 表格已截断");
        assertThat(tsvOut).contains("id\tstage\tnotes");
        assertThat(tsvOut).contains("省略首列主键");
        assertThat(tsvOut.length()).isLessThanOrEqualTo(1000);

        StringBuilder inconsistent = new StringBuilder();
        for (int i = 1; i <= 25; i++) {
            if (i % 3 == 0) {
                inconsistent.append("a,b,c,d,e,").append("x".repeat(30)).append("\n");
            } else if (i % 3 == 1) {
                inconsistent.append("a,b,").append("y".repeat(30)).append("\n");
            } else {
                inconsistent.append("a,b,c,d,").append("z".repeat(30)).append("\n");
            }
        }
        String fallbackOut =
                ToolOutputIngressSupport.truncateForContext("tc_not_csv", inconsistent.toString(), 600, true);
        assertThat(fallbackOut).doesNotContain("CSV 表格");
        assertThat(fallbackOut).contains("已省略");
        assertThat(fallbackOut.length()).isLessThanOrEqualTo(600);
    }

    @Test
    void truncateLogOutputCapsOversizedErrorLine() {
        StringBuilder sb = new StringBuilder();
        for (int i = 1; i <= 30; i++) {
            if (i == 16) {
                sb.append("2026-12-12 10:00:16 ERROR oversized_stack ").append("E".repeat(1600)).append("\n");
            } else {
                sb.append("2026-12-12 10:00:").append(String.format("%02d", i))
                        .append(" INFO line_").append(i).append("\n");
            }
        }

        String out = ToolOutputIngressSupport.truncateForContext("tc_biglog", sb.toString(), 800, false);

        assertThat(out).contains("日志/堆栈已截断");
        assertThat(out).contains("超出日志预览上限");
        assertThat(out).doesNotContain("get_tool_call_result");
        assertThat(out.length()).isLessThanOrEqualTo(800);
    }

    @Test
    void truncatePlainTextAlignsToNewlineAndHandlesNoNewline() {
        StringBuilder multiLine = new StringBuilder();
        for (int i = 1; i <= 60; i++) {
            multiLine.append("LINE_").append(String.format("%02d", i)).append("_CONTENT_ABCDEF\n");
        }
        String multiOut =
                ToolOutputIngressSupport.truncateForContext("tc_plain", multiLine.toString(), 600, false);
        assertThat(multiOut).contains("LINE_01_CONTENT_ABCDEF");
        assertThat(multiOut).contains("LINE_60_CONTENT_ABCDEF");
        assertThat(multiOut).contains("已省略");
        assertThat(multiOut).contains("ABCDEF\n... [已省略");
        assertThat(multiOut).doesNotContain("get_tool_call_result");
        assertThat(multiOut.length()).isLessThanOrEqualTo(600);

        String noNewline = "N".repeat(1500);
        String noNewlineOut =
                ToolOutputIngressSupport.truncateForContext("tc_flat", noNewline, 600, false);
        assertThat(noNewlineOut).contains("已省略");
        assertThat(noNewlineOut.length()).isLessThanOrEqualTo(600);
    }

    @Test
    void offloadSkipsNonStructuredOutputAndFallsBackOnStorageFailure() throws Exception {
        RunIntegrationTestSupport.withIsolatedPg(
                "run_ingress_offload_err",
                ctx -> {
                    Instant now = ctx.clock().instant();
                    RunIntegrationTestSupport.seedUser(ctx.jdbc(), "usr_1", UserRole.MEMBER, now);
                    RunIntegrationTestSupport.seedSession(ctx.jdbc(), "ses_off_2", "usr_1", null, now);
                    RunIntegrationTestSupport.seedRun(
                            ctx.transactionTemplate(), ctx.jdbc(), "run_off_2", "ses_off_2", "usr_1",
                            RunStatus.RUNNING, now);
                    RunIntegrationTestSupport.seedToolCall(
                            ctx.jdbc(), "rtcall_off_2", "run_off_2", "ses_off_2", "tc_off_2",
                            1L, 0L, "mcp_ats", ToolKind.MCP.value(), "ats_list_candidates",
                            RunToolCallStatus.COMPLETED.value(), null, null, null, null, now);

                    Map<String, byte[]> store = new ConcurrentHashMap<>();
                    ObjectStorageService okStorage = new ObjectStorageService(StorageProperties.defaults()) {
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
                    SessionFileService okFileService = new SessionFileService(
                            ctx.sessionFileMapper(), ctx.sessionMapper(), okStorage,
                            ctx.transactionTemplate(), ctx.clock());

                    String plainText = "普通文本内容".repeat(250);
                    ToolOutputIngressSupport.IngestResult plainRes = ToolOutputIngressSupport.ingestForContext(
                            okFileService, "ses_off_2", "usr_1", "rtcall_off_2", "tc_plain_off",
                            plainText, 800, true, true);
                    assertThat(plainRes.offload().isPresent()).isFalse();

                    String logText = ("2026-12-12 10:00:00 ERROR fail_msg " + "X".repeat(80) + "\n").repeat(30);
                    ToolOutputIngressSupport.IngestResult logRes = ToolOutputIngressSupport.ingestForContext(
                            okFileService, "ses_off_2", "usr_1", "rtcall_off_2", "tc_log_off",
                            logText, 800, true, true);
                    assertThat(logRes.offload().isPresent()).isFalse();

                    ObjectStorageService failingStorage = new ObjectStorageService(StorageProperties.defaults()) {
                        @Override
                        public void putBytes(String key, byte[] content, String contentType) {
                            throw new IllegalStateException("storage down");
                        }

                        @Override
                        public InputStream getStream(String key) {
                            throw new IllegalStateException("storage down");
                        }

                        @Override
                        public void delete(String key) {
                            throw new IllegalStateException("storage down");
                        }
                    };
                    SessionFileService failingFileService = new SessionFileService(
                            ctx.sessionFileMapper(), ctx.sessionMapper(), failingStorage,
                            ctx.transactionTemplate(), ctx.clock());

                    StringBuilder json = new StringBuilder("[");
                    for (int i = 1; i <= 25; i++) {
                        if (i > 1) {
                            json.append(",");
                        }
                        json.append("{\"candidate_id\":\"CAND-").append(String.format("%03d", i))
                                .append("\",\"notes\":\"").append("详细记录".repeat(25)).append("\"}");
                    }
                    json.append("]");

                    ToolOutputIngressSupport.IngestResult fallbackRes = ToolOutputIngressSupport.ingestForContext(
                            failingFileService, "ses_off_2", "usr_1", "rtcall_off_2", "tc_off_2",
                            json.toString(), 800, true, true);
                    assertThat(fallbackRes.offload().isPresent()).isFalse();
                    assertThat(fallbackRes.content()).contains("JSON 数组已截断");
                    assertThat(fallbackRes.content().length()).isLessThanOrEqualTo(800);
                });
    }

    @Test
    void truncateJsonArrayAndCsvAlwaysPreserveFullFooterAndOffloadFileId() {
        StringBuilder json = new StringBuilder("[");
        StringBuilder csv = new StringBuilder("candidate_id,stage,notes\n");
        for (int i = 1; i <= 40; i++) {
            if (i > 1) {
                json.append(",");
            }
            String id = "CAND-" + String.format("%03d", i);
            json.append("{\"candidate_id\":\"").append(id)
                    .append("\",\"notes\":\"").append("面试记录与项目背景详情".repeat(8)).append("\"}");
            csv.append(id).append(",终面,").append("结构化评估内容".repeat(8)).append("\n");
        }
        json.append("]");

        OffloadResult offload = new OffloadResult(
                "file_019abcdef123456",
                "tool_output_rtcall_1.json",
                List.of("candidate_id", "notes"),
                40);

        String jsonOut = ToolOutputIngressSupport.truncateForContext(
                "call_json_footer", json.toString(), 1500, true, offload);
        assertThat(jsonOut.length()).isLessThanOrEqualTo(1500);
        assertThat(jsonOut).contains("file_id=file_019abcdef123456");
        assertThat(jsonOut).contains("get_tool_call_result(tool_call_id=\"call_json_footer\")");

        OffloadResult csvOffload = new OffloadResult(
                "file_019abcdef123456",
                "tool_output_rtcall_2.csv",
                List.of("candidate_id", "stage", "notes"),
                40);
        String csvOut = ToolOutputIngressSupport.truncateForContext(
                "call_csv_footer", csv.toString(), 1500, true, csvOffload);
        assertThat(csvOut.length()).isLessThanOrEqualTo(1500);
        assertThat(csvOut).contains("file_id=file_019abcdef123456");
        assertThat(csvOut).contains("get_tool_call_result(tool_call_id=\"call_csv_footer\")");
    }
}
