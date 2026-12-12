package com.athena.eval.grader;

import com.athena.common.Ids;
import com.athena.config.JacksonConfig;
import com.athena.eval.entity.EvalGraderResultEntity;
import com.athena.eval.enums.EvalGraderType;
import com.athena.eval.model.EvalCaseModels.GraderSpec;
import com.athena.eval.model.EvalRunModels.JudgeConfig;
import com.athena.eval.model.GraderEvidence;
import com.athena.llm.client.OpenAiStreamingClient;
import com.athena.llm.client.OpenAiStreamingClient.ChatCompletionRequest;
import com.athena.llm.client.OpenAiStreamingClient.ChatMessage;
import com.athena.llm.client.OpenAiStreamingClient.CompleteResult;
import com.athena.llm.model.LlmModels.RuntimeModelProfile;
import com.athena.llm.service.ModelProfileService;
import com.athena.run.entity.RunToolCallEntity;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * 基于 LLM-as-a-Judge 的结构化语义与忠实度评分器。
 */
@Component
public class LlmJudgeGrader {

    private static final Logger log = LoggerFactory.getLogger(LlmJudgeGrader.class);
    private static final ObjectMapper JSON = JacksonConfig.sharedJsonMapper();

    private final ModelProfileService modelProfileService;
    private final OpenAiStreamingClient llmClient;

    @Autowired
    public LlmJudgeGrader(
            ModelProfileService modelProfileService, OpenAiStreamingClient llmClient) {
        this.modelProfileService = modelProfileService;
        this.llmClient = llmClient;
    }

    public EvalGraderResultEntity evaluate(
            String trialId,
            String graderName,
            GraderSpec graderDef,
            TrialEvidence evidence,
            Instant now) {
        String judgeModelId = resolveJudgeModelId(graderDef, evidence.judgeConfig());
        double passThreshold = graderDef != null ? graderDef.effectivePassThreshold() : 0.7;
        String rubric =
                graderDef != null && graderDef.rubric() != null
                        ? graderDef.rubric()
                        : "评估助手回复是否准确、完整、有依据地回答了用户问题。";
        String referenceAnswer = graderDef != null ? graderDef.referenceAnswer() : null;

        String prompt = buildJudgePrompt(evidence, rubric, referenceAnswer);

        EvalGraderResultEntity result = new EvalGraderResultEntity();
        result.setId(Ids.newId("escore"));
        result.setTrialId(trialId);
        result.setGraderName(graderName);
        result.setGraderType(EvalGraderType.LLM_JUDGE);
        result.setMaxScore(BigDecimal.ONE);
        result.setJudgeModelProfileId(judgeModelId);
        result.setCreatedAt(now);

        Integer inputTokens = null;
        Integer outputTokens = null;
        try {
            int timeoutSeconds = 120;
            if (evidence.deadline() != null) {
                long remainingMs = Duration.between(now, evidence.deadline()).toMillis();
                if (remainingMs <= 0) {
                    throw new IllegalStateException("eval_grading_timeout");
                }
                timeoutSeconds = Math.max(1, (int) Math.ceil(remainingMs / 1000.0));
            }
            RuntimeModelProfile runtime = modelProfileService.resolveRuntimeCredentials(judgeModelId);
            if (runtime != null) {
                result.setJudgeModelProfileId(runtime.id());
            }
            ChatCompletionRequest req =
                    new ChatCompletionRequest(
                            List.of(
                                    ChatMessage.ofText(
                                            "system",
                                            "你是一个严谨的 AI Agent 评测裁判。请严格根据提供的对话记录、工具轨迹和评分标准进行客观打分，"
                                                    + "并仅输出合法的 JSON 对象，不要包含任何额外说明或 Markdown 标记。"
                                                    + "JSON 格式: {\"score\": <0.0到1.0之间的浮点数>, \"passed\": <boolean>, \"reasoning\": \"<中文简明理由>\", \"evidence\": [\"...\"]}"),
                                    ChatMessage.ofText("user", prompt)),
                            null,
                            null,
                            1024,
                            0.0,
                            timeoutSeconds,
                            timeoutSeconds);
            CompleteResult completion = llmClient.complete(runtime, req);
            if (completion != null && completion.usage() != null) {
                inputTokens = completion.usage().inputTokens();
                outputTokens = completion.usage().outputTokens();
            }
            String raw = completion != null ? completion.content() : "";
            JsonNode node = parseJsonLenient(raw);
            if (node == null
                    || !node.isObject()
                    || !node.has("score")
                    || !node.get("score").isNumber()
                    || !Double.isFinite(node.get("score").asDouble())) {
                throw new IllegalStateException("llm_judge_missing_numeric_score");
            }
            double rawScore = node.get("score").asDouble();
            if (!Double.isFinite(rawScore) || rawScore < 0.0 || rawScore > 1.0) {
                throw new IllegalStateException("llm_judge_score_out_of_range");
            }
            if (node.has("passed") && !node.get("passed").isBoolean()) {
                throw new IllegalStateException("llm_judge_invalid_passed_flag");
            }
            double score = rawScore;
            boolean passed =
                    node.has("passed")
                            ? node.get("passed").asBoolean() && score >= passThreshold
                            : score >= passThreshold;
            String reasoning =
                    node.has("reasoning") ? node.get("reasoning").asText("") : raw;

            List<Object> judgeEvidence =
                    node.has("evidence")
                            ? JSON.convertValue(
                                    node.get("evidence"), new TypeReference<List<Object>>() {})
                            : null;
            result.setScore(BigDecimal.valueOf(score).setScale(4, RoundingMode.HALF_UP));
            result.setPassed(passed);
            result.setReasoning(reasoning);
            result.setEvidence(
                    GraderEvidence.llmJudge(inputTokens, outputTokens, passThreshold, judgeEvidence));
        } catch (Exception ex) {
            log.warn("llm_judge_failed trial_id={} grader={} err={}", trialId, graderName, ex.getMessage());
            result.setScore(BigDecimal.ZERO);
            result.setPassed(false);
            result.setReasoning("LLM Judge 调用或解析失败: " + ex.getMessage());
            result.setEvidence(
                    GraderEvidence.llmJudgeError(inputTokens, outputTokens, ex.getClass().getSimpleName()));
        }
        return result;
    }

    private static String resolveJudgeModelId(GraderSpec graderDef, JudgeConfig judgeConfig) {
        if (graderDef != null && graderDef.modelProfileId() != null) {
            return graderDef.modelProfileId();
        }
        if (judgeConfig != null && judgeConfig.modelProfileId() != null) {
            return judgeConfig.modelProfileId();
        }
        return null;
    }

    private static String buildJudgePrompt(
            TrialEvidence evidence, String rubric, String referenceAnswer) {
        StringBuilder sb = new StringBuilder();
        sb.append("## 评分标准 (Rubric)\n").append(rubric).append("\n\n");
        if (referenceAnswer != null && !referenceAnswer.isBlank()) {
            sb.append("## 参考答案\n").append(referenceAnswer).append("\n\n");
        }
        sb.append("## 用户输入序列\n");
        List<String> turns = evidence.userTurns() != null ? evidence.userTurns() : List.of();
        for (int i = 0; i < turns.size(); i++) {
            sb.append(i + 1).append(". ").append(turns.get(i)).append('\n');
        }
        sb.append("\n## 工具调用轨迹\n");
        List<RunToolCallEntity> calls = evidence.toolCalls() != null ? evidence.toolCalls() : List.of();
        if (calls.isEmpty()) {
            sb.append("(无工具调用)\n");
        } else {
            for (RunToolCallEntity tc : calls) {
                sb.append("- ")
                        .append(tc.getFunctionName() != null ? tc.getFunctionName() : tc.getToolId())
                        .append(" [status=").append(tc.getStatus())
                        .append(Boolean.TRUE.equals(tc.getMocked()) ? ", MOCKED" : "")
                        .append("]\n");
            }
        }
        sb.append("\n## 被测助手最终回复\n")
                .append(evidence.finalAssistantReply() != null ? evidence.finalAssistantReply() : "(空)");
        return sb.toString();
    }

    private static JsonNode parseJsonLenient(String raw) throws Exception {
        String trimmed = raw != null ? raw.trim() : "";
        if (trimmed.startsWith("```")) {
            int firstNewline = trimmed.indexOf('\n');
            if (firstNewline > 0) {
                trimmed = trimmed.substring(firstNewline + 1);
            }
            if (trimmed.endsWith("```")) {
                trimmed = trimmed.substring(0, trimmed.length() - 3);
            }
            trimmed = trimmed.trim();
        }
        return JSON.readTree(trimmed);
    }
}
