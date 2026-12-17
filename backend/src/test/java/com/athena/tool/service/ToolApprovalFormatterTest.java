package com.athena.tool.service;

import static org.assertj.core.api.Assertions.assertThat;

import com.athena.tool.model.ToolModels.ApprovalCardProjection;
import com.athena.tool.model.ToolModels.FormattedToolArgument;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class ToolApprovalFormatterTest {

    private final ToolApprovalFormatter formatter = new ToolApprovalFormatter();

    @Test
    void formatApprovalCard_andResolveDisplayName_andRenderSummary() {
        ApprovalCardProjection card = formatter.formatApprovalCard(
                "tool_1",
                "mcp",
                "mcp__abc",
                "审批报销单",
                "为 [(${fmt(args['employee'])})] 审批 [(${fmt(args['amount'])})] 元（原样文本 {missing}）",
                Map.of("employee", "员工", "amount", "金额"),
                Map.of("employee", "张三", "amount", 500, "secret_token", "hidden"));

        assertThat(card.displayName()).isEqualTo("审批报销单");
        assertThat(card.approvalSummary()).isEqualTo("为 张三 审批 500 元（原样文本 {missing}）");
        assertThat(card.formattedArguments()).hasSize(2);
        assertThat(card.hiddenArgumentCount()).isEqualTo(1);

        assertThat(formatter.resolveDisplayName("builtin_knowledge_search", "builtin", null, null))
                .isEqualTo("查阅企业知识库");
        assertThat(formatter.resolveDisplayName("unknown", "builtin", "sandbox_execute", null))
                .isEqualTo("沙盒执行脚本");
        assertThat(formatter.renderApprovalSummary("   ", Map.of())).isNull();
    }

    @Test
    void projectWhitelistedResults_handlesStructuredAndJsonTextAndInvalidJson() {
        Map<String, String> labels = new LinkedHashMap<>();
        labels.put("status", "状态");
        labels.put("amount", "金额");

        List<FormattedToolArgument> fromStructured = formatter.projectWhitelistedResults(
                Map.of("structured", Map.of("status", "approved", "amount", 100, "internal_id", "x")),
                labels);
        assertThat(fromStructured).hasSize(2);

        List<FormattedToolArgument> fromJsonText = formatter.projectWhitelistedResults(
                Map.of("text", "{\"status\":\"ok\",\"amount\":42}"),
                labels);
        assertThat(fromJsonText).hasSize(2);

        assertThat(formatter.projectWhitelistedResults(Map.of("text", "not json"), labels)).isEmpty();
        assertThat(formatter.projectWhitelistedResults(Map.of(), labels)).isEmpty();
    }

    @Test
    void formatArgumentValue_handlesAllTypesAndTruncation() {
        assertThat(formatter.formatArgumentValue(null)).isEqualTo("无");
        assertThat(formatter.formatArgumentValue(true)).isEqualTo("是");
        assertThat(formatter.formatArgumentValue(false)).isEqualTo("否");
        assertThat(formatter.formatArgumentValue(123)).isEqualTo("123");
        assertThat(formatter.formatArgumentValue("a\u0000b\tc")).isEqualTo("ab\tc");
        assertThat(formatter.formatArgumentValue("x".repeat(600))).hasSize(ToolApprovalFormatter.MAX_FORMATTED_ARGUMENT_VALUE_CHARS);
        assertThat(formatter.formatArgumentValue(List.of())).isEqualTo("无");
        assertThat(formatter.formatArgumentValue(List.of("A", "B", 3))).isEqualTo("A、B、3");
        assertThat(formatter.formatArgumentValue(List.of(Map.of("k", "v")))).contains("\"k\":\"v\"");
        assertThat(formatter.formatArgumentValue(Map.of())).isEqualTo("无");
        assertThat(formatter.formatArgumentValue(Map.of("a", 1))).contains("\"a\":1");
    }
}
