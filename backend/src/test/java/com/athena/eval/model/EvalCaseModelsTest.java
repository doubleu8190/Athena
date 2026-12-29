package com.athena.eval.model;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.athena.config.JacksonConfig;
import com.athena.eval.enums.EvalApprovalAction;
import com.athena.eval.enums.EvalGraderRule;
import com.athena.eval.enums.EvalGraderType;
import com.athena.eval.enums.EvalMockStatus;
import com.athena.eval.model.EvalCaseModels.ApprovalPolicy;
import com.athena.preference.enums.MemoryScope;
import com.athena.eval.model.EvalCaseModels.ApprovalRule;
import com.athena.eval.model.EvalCaseModels.AttachmentRef;
import com.athena.eval.model.EvalCaseModels.ContextSetup;
import com.athena.eval.model.EvalCaseModels.EvalCasePayload;
import com.athena.eval.model.EvalCaseModels.EvalTurn;
import com.athena.eval.model.EvalCaseModels.GraderSpec;
import com.athena.eval.model.EvalCaseModels.InitialMemory;
import com.athena.eval.model.EvalCaseModels.ToolMockMatch;
import com.athena.eval.model.EvalCaseModels.ToolMockResponse;
import com.athena.eval.model.EvalCaseModels.ToolMockRule;
import com.athena.web.DomainException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.exc.UnrecognizedPropertyException;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class EvalCaseModelsTest {

    private static final ObjectMapper JSONB = JacksonConfig.createJsonbMapper();

    @Test
    void deserializesLegacyShorthandAndRoundTripsSnakeCaseJsonb() throws Exception {
        String legacyJson =
                """
                {
                  "case_id": "ecase_1",
                  "case_key": "refund_check",
                  "title": "售后退货规则",
                  "severity": "critical",
                  "legacy_extra_field": "ignored",
                  "context_setup": {
                    "project_id": "proj_1",
                    "default_skill_ids": ["skill_a"],
                    "knowledge_base_ids": ["kb_1"],
                    "attachments": ["sfile_1", {"file_id": "sfile_2"}],
                    "initial_memories": [{"content": "偏好简短回复", "scope": "personal", "pinned": true}]
                  },
                  "turns": [
                    "超过15天能退货吗？",
                    {"role": "user", "content": "确认订单号 ORD-1", "trigger": "on_waiting_for_input"}
                  ],
                  "tool_mocks": [
                    {
                      "tool_name": "ticket_get",
                      "match": {"args_regex": {"order_id": "ORD-[0-9]+"}},
                      "response": {"status": "success", "output": "OK"}
                    }
                  ],
                  "approval_policy": {
                    "default_action": "fail",
                    "rules": [{"tool_name": "sandbox_execute", "action": "approve", "comment": "ok"}]
                  },
                  "graders": [
                    {"type": "rule", "name": "kw", "rule": "contains_keywords", "params": {"keywords": ["退货"]}},
                    {"type": "llm_judge", "name": "judge", "rubric": "准确回答", "pass_threshold": 0.8}
                  ]
                }
                """;

        EvalCasePayload payload = JSONB.readValue(legacyJson, EvalCasePayload.class);
        assertThat(payload.caseKey()).isEqualTo("refund_check");
        assertThat(payload.contextSetup().projectId()).isEqualTo("proj_1");
        assertThat(payload.contextSetup().attachments())
                .containsExactly(new AttachmentRef("sfile_1"), new AttachmentRef("sfile_2"));
        assertThat(payload.contextSetup().initialMemories())
                .containsExactly(new InitialMemory("偏好简短回复", MemoryScope.PERSONAL, "fact", true));
        assertThat(payload.turns())
                .containsExactly(
                        EvalTurn.user("超过15天能退货吗？"),
                        EvalTurn.onWaitingForInput("确认订单号 ORD-1"));
        assertThat(payload.toolMocks()).hasSize(1);
        assertThat(payload.approvalPolicy().rules())
                .containsExactly(new ApprovalRule("sandbox_execute", EvalApprovalAction.APPROVE, "ok"));
        assertThat(payload.graders()).hasSize(2);

        String serialized = JSONB.writeValueAsString(payload);
        assertThat(serialized)
                .contains("context_setup", "default_skill_ids", "tool_mocks", "approval_policy")
                .doesNotContain("legacy_extra_field");
        EvalCasePayload reparsed = JSONB.readValue(serialized, EvalCasePayload.class);
        assertThat(reparsed).isEqualTo(payload);
    }

    @Test
    void deserializesLlmJudgeWithArbitraryLegacyRuleWhileRejectingInvalidRuleGrader()
            throws Exception {
        GraderSpec llmJudge =
                JSONB.readValue(
                        """
                        {"type":"llm_judge","rule":"custom","rubric":"test","weight":"1.5","pass_threshold":"0.7"}
                        """,
                        GraderSpec.class);
        assertThat(llmJudge.type()).isEqualTo(EvalGraderType.LLM_JUDGE);
        assertThat(llmJudge.rule()).isNull();
        assertThat(llmJudge.rubric()).isEqualTo("test");
        assertThat(llmJudge.weight()).isEqualTo(1.5);
        assertThat(llmJudge.passThreshold()).isEqualTo(0.7);
        assertThatCode(() -> EvalCaseValidator.validateGraders(List.of(llmJudge)))
                .doesNotThrowAnyException();

        assertThatThrownBy(
                        () ->
                                JSONB.readValue(
                                        """
                                        {"type":"rule","rule":"custom"}
                                        """,
                                        GraderSpec.class))
                .isInstanceOf(com.fasterxml.jackson.databind.exc.InvalidFormatException.class);
    }

    @Test
    void deserializesIncludeTrajectoryFlagForGraderSpec() throws Exception {
        GraderSpec parsed =
                JSONB.readValue(
                        """
                        {"type":"llm_judge","rubric":"检查工具轨迹","include_trajectory":true}
                        """,
                        GraderSpec.class);
        assertThat(parsed.includeTrajectory()).isTrue();
        assertThat(parsed.shouldIncludeTrajectory()).isTrue();
        assertThat(JSONB.writeValueAsString(parsed)).contains("\"include_trajectory\":true");

        GraderSpec defaulted =
                JSONB.readValue("{\"type\":\"llm_judge\"}", GraderSpec.class);
        assertThat(defaulted.includeTrajectory()).isNull();
        assertThat(defaulted.shouldIncludeTrajectory()).isFalse();
    }

    @Test
    void rejectsUnknownFieldsInToolMockMatch() {
        String invalidJson =
                """
                {
                  "tool_name": "ticket_get",
                  "match": {"unknown_matcher": {"a": "b"}},
                  "response": {"status": "success", "output": "OK"}
                }
                """;
        assertThatThrownBy(() -> JSONB.readValue(invalidJson, ToolMockRule.class))
                .isInstanceOf(UnrecognizedPropertyException.class);
    }

    @Test
    void validatorRejectsInvalidCaseConfigurations() {
        assertThatThrownBy(
                        () ->
                                EvalCaseValidator.validateContextSetup(
                                        new ContextSetup(
                                                null,
                                                List.of(),
                                                List.of(),
                                                List.of(new AttachmentRef("  ")),
                                                List.of())))
                .isInstanceOf(DomainException.class);

        assertThatThrownBy(
                        () ->
                                EvalCaseValidator.validateTurns(
                                        List.of(new EvalTurn("assistant", "hi", null))))
                .isInstanceOf(DomainException.class);

        assertThatThrownBy(
                        () ->
                                EvalCaseValidator.validateToolMocks(
                                        List.of(
                                                new ToolMockRule(
                                                        "ticket_get",
                                                        new ToolMockMatch(
                                                                null, Map.of("id", "[invalid")),
                                                        new ToolMockResponse(
                                                                EvalMockStatus.SUCCESS, "ok", null)))))
                .isInstanceOf(DomainException.class);

        assertThatThrownBy(() -> EvalApprovalAction.fromValue("allow_all"))
                .isInstanceOf(IllegalArgumentException.class);

        assertThatThrownBy(() -> EvalGraderRule.fromValue("non_existent_rule"))
                .isInstanceOf(IllegalArgumentException.class);

        assertThatThrownBy(
                        () ->
                                EvalCaseValidator.validateGraders(
                                        List.of(
                                                GraderSpec.rule(
                                                        "bad_regex",
                                                        EvalGraderRule.REGEX_MATCH,
                                                        Map.of("pattern", "[unclosed")))))
                .isInstanceOf(DomainException.class);

        assertThatThrownBy(
                        () ->
                                EvalCaseValidator.validateGraders(
                                        List.of(
                                                new GraderSpec(
                                                        EvalGraderType.LLM_JUDGE,
                                                        "judge",
                                                        1.0,
                                                        null,
                                                        null,
                                                        null,
                                                        "rubric",
                                                        null,
                                                        1.5))))
                .isInstanceOf(DomainException.class);
    }

    @Test
    void validatorCountsMetadataLengthsByUnicodeCodePoints() {
        String emoji = "\uD83D\uDE00";
        assertThat(emoji.length()).isEqualTo(2);
        assertThat(emoji.codePointCount(0, emoji.length())).isEqualTo(1);

        assertThatCode(
                        () ->
                                EvalCaseValidator.validateMetadata(
                                        " " + emoji.repeat(128) + " ",
                                        " " + emoji.repeat(255) + " ",
                                        " " + emoji.repeat(64) + " ",
                                        "cases[0]"))
                .doesNotThrowAnyException();

        assertThatThrownBy(
                        () -> EvalCaseValidator.validateCaseKey(emoji.repeat(129), "cases[0]"))
                .isInstanceOf(DomainException.class)
                .satisfies(
                        ex -> {
                            DomainException de = (DomainException) ex;
                            assertThat(de.getCode()).isEqualTo("eval_case_key_too_long");
                            assertThat(de.getField()).isEqualTo("case_key");
                            assertThat(de.getMemberPath()).isEqualTo("cases[0]");
                        });

        assertThatThrownBy(
                        () -> EvalCaseValidator.validateTitle(emoji.repeat(256), "cases[0]"))
                .isInstanceOf(DomainException.class)
                .satisfies(
                        ex -> {
                            DomainException de = (DomainException) ex;
                            assertThat(de.getCode()).isEqualTo("eval_case_title_too_long");
                            assertThat(de.getField()).isEqualTo("title");
                            assertThat(de.getMemberPath()).isEqualTo("cases[0]");
                        });

        assertThatThrownBy(
                        () -> EvalCaseValidator.validateCategory(emoji.repeat(65), "cases[0]"))
                .isInstanceOf(DomainException.class)
                .satisfies(
                        ex -> {
                            DomainException de = (DomainException) ex;
                            assertThat(de.getCode()).isEqualTo("eval_case_category_too_long");
                            assertThat(de.getField()).isEqualTo("category");
                            assertThat(de.getMemberPath()).isEqualTo("cases[0]");
                        });
    }
}
