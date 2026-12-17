package com.athena.tool.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class ApprovalSummaryRendererTest {

    private final ApprovalSummaryRenderer renderer = new ApprovalSummaryRenderer();

    @Test
    void rendersOutputFormattingConditionsAndTernary() {
        Map<String, Object> arguments = new LinkedHashMap<>();
        arguments.put("name", "张三");
        arguments.put("count", 2);
        arguments.put("urgent", true);
        arguments.put("empty", null);

        String template =
                "[(${fmt(args['name'])})]提交[(${fmt(args['count'])})]笔"
                        + "[(${args['count'] > 1 ? '批量' : '单笔'})]申请"
                        + "[# th:if=\"${args['urgent'] == true}\"]（加急）[/]"
                        + "[# th:unless=\"${args['urgent'] == true}\"]（普通）[/]，"
                        + "空值[(${fmt(args['empty'])})]，缺参[(${fmt(args['missing'])})]";

        assertEquals(
                "张三提交2笔批量申请（加急），空值无，缺参无",
                renderer.render(template, arguments));
    }

    @Test
    void rendersNestedLoopsAndFormatsItems() {
        Map<String, Object> arguments = new LinkedHashMap<>();
        arguments.put("items", List.of("报销", 12, true));
        arguments.put("groups", List.of(List.of("甲", "乙"), List.of()));

        String template =
                "[# th:each=\"item : ${args['items']}\"][(${fmt(item)})]；[/]"
                        + "[# th:each=\"group : ${args['groups']}\"]"
                        + "【[# th:each=\"item : ${group}\"][(${fmt(item)})],[/]】"
                        + "[/]";

        assertEquals("报销；12；是；【甲,乙,】【】", renderer.render(template, arguments));
    }

    @Test
    void treatsBracesAndRenderedArgumentTextAsPlainText() {
        Map<String, Object> arguments = new LinkedHashMap<>();
        arguments.put("employee", "李四");
        arguments.put("payload", "[[${fmt(args['employee'])}]] [(${fmt(args['employee'])})]");
        arguments.put("a\"b\\c)]", "特殊参数值");

        assertEquals("{employee}", renderer.render("{employee}", arguments));
        assertEquals(
                "[[${fmt(args['employee'])}]] [(${fmt(args['employee'])})]",
                renderer.render("[(${fmt(args['payload'])})]", arguments));
        assertEquals(
                "特殊参数值",
                renderer.render(
                        "[(${fmt(args[\"a\\u0022b\\u005cc\\u0029\\u005d\"])})]",
                        arguments));
    }

    @Test
    void returnsNullForMissingInputAndRejectsTemplateExecutionFailure() {
        assertNull(renderer.render("   ", Map.of()));
        assertNull(renderer.render("[(${fmt(args['name'])})]", Map.of("name", "   ")));
        List<Integer> oversized = new ArrayList<>();
        for (int index = 0; index < ApprovalRenderBudget.MAX_ARGUMENT_NODES; index++) {
            oversized.add(index);
        }
        assertNull(renderer.render(
                "[(${fmt(args['items'])})]",
                Map.of("items", oversized)));
        assertNull(renderer.render(
                "[# th:each=\"item : ${args['map']}\"][(${fmt(item)})][/]",
                Map.of("map", Map.of("a", "b"))));
        assertNull(renderer.render(
                "[# th:each=\"item : ${args['value']}\"][(${fmt(item)})][/]",
                Map.of("value", "scalar")));
    }

    @Test
    void appliesLoopExpressionAndOutputBudgetsWithVisibleEllipsis() {
        List<String> items = new ArrayList<>();
        for (int index = 0; index < ApprovalRenderBudget.MAX_LOOP_ITERATIONS + 1; index++) {
            items.add("项" + index);
        }
        Map<String, Object> arguments = Map.of("items", items);

        String loopLimited = renderer.render(
                "开始：[# th:each=\"item : ${args['items']}\"][(${fmt(item)})][/]",
                arguments);
        assertEquals("开始：…", loopLimited);

        String longItem = "长".repeat(200);
        String outputLimited = renderer.render(
                "[# th:each=\"item : ${args['items']}\"][(${fmt(item)})][/]",
                Map.of("items", List.of(longItem, longItem, longItem, longItem, longItem, longItem)));
        assertTrue(outputLimited.endsWith("…"));
        assertEquals(ApprovalSummaryRenderer.MAX_SUMMARY_CHARS, outputLimited.length());

        String expressionLimited = renderer.render(
                "[(${fmt(args['name'])})]".repeat(ApprovalRenderBudget.MAX_EXPRESSION_EVALUATIONS + 1),
                Map.of("name", "值"));
        assertTrue(expressionLimited.endsWith("…"));

        assertEquals(
                "正常",
                renderer.render(
                        "[# th:each=\"item : ${args['items']}\"]正常[/]",
                        Map.of("items", List.of("项"))));
    }

    @Test
    void rejectsUnsupportedExpressionsAndProcessorsDuringValidation() {
        List<String> invalid = List.of(
                "[(${T(java.lang.Runtime).getRuntime().exec('id')})]",
                "[(${@dataSource.getConnection()})]",
                "[(${args['name'].getClass()})]",
                "[(${fmt(__${args['name']}__)})]",
                "[(${fmt(unknown)})]",
                "[(${args['name']})]",
                "[# th:if=\"${args['urgent']}\"]x[/]",
                "[# th:if=\"${T(java.lang.Boolean).TRUE}\"]x[/]",
                "[# th:utext=\"${fmt(args['name'])}\"]x[/]",
                "[# th:each=\"item, stat : ${args['items']}\"][(${fmt(item)})][/]",
                "[# th:each=\"args : ${args['items']}\"][/]",
                "[# th:if=\"${true}\"]未闭合",
                "[x th:utext=\"${fmt(args['name'])}\"]",
                "[/th:block]",
                "[div]",
                "[[${fmt(args['name'])}]]",
                "[(${fmt(args['name'])})] 多出[/]",
                "[(${fmt(args['name']) + 1})]");

        for (String template : invalid) {
            assertThrows(
                    ApprovalTemplateSyntaxException.class,
                    () -> renderer.validateTemplate(template),
                    template);
            assertNull(renderer.render(template, Map.of("name", "值")), template);
        }
    }

    @Test
    void rendersAndValidatesResultTemplatesWithResultRootVariable() {
        String template =
                "状态：[(${fmt(result['status'])})]"
                        + "[# th:if=\"${result['ok'] == true}\"]（通过）[/]"
                        + "[# th:each=\"item : ${result['items']}\"]；[(${fmt(item)})][/]";
        renderer.validateResultTemplate(template);
        assertEquals(
                "状态：completed（通过）；A；B",
                renderer.renderResult(
                        template,
                        Map.of("status", "completed", "ok", true, "items", List.of("A", "B")),
                        "tool_res"));

        assertThrows(
                ApprovalTemplateSyntaxException.class,
                () -> renderer.validateResultTemplate("[(${fmt(args['status'])})]"));
        assertThrows(
                ApprovalTemplateSyntaxException.class,
                () ->
                        renderer.validateResultTemplate(
                                "[# th:each=\"result : ${result['items']}\"][/ ]"));
        assertNull(
                renderer.renderResult("[(${fmt(args['status'])})]", Map.of("status", "ok"), "t"));

        // 验证大结果对象（超过参数 512 节点上限，但在 8192 节点以内）可正常渲染
        List<Map<String, Object>> largeItems = new java.util.ArrayList<>();
        for (int i = 0; i < 20; i++) {
            Map<String, Object> row = new java.util.LinkedHashMap<>();
            for (int k = 0; k < 30; k++) {
                row.put("field_" + k, "val_" + i + "_" + k);
            }
            largeItems.add(row);
        }
        assertEquals(
                "共 20 条记录",
                renderer.renderResult(
                        "共 [(${fmt(result['total'])})] 条记录",
                        Map.of("total", 20, "items", largeItems),
                        "large_result"));
    }
}
