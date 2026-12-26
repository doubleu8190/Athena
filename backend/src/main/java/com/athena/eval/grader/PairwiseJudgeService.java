package com.athena.eval.grader;

import com.athena.config.JacksonConfig;
import com.athena.llm.client.LlmClient;
import com.athena.llm.client.LlmCompleteResult;
import com.athena.llm.client.LlmMessage;
import com.athena.llm.client.LlmRequest;
import com.athena.llm.client.LlmRole;
import com.athena.llm.model.LlmModels.RuntimeModelProfile;
import com.athena.llm.service.ModelProfileService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.List;
import java.util.concurrent.ThreadLocalRandom;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

@Service
public class PairwiseJudgeService {

    private static final ObjectMapper JSON = JacksonConfig.sharedJsonMapper();
    private static final String SYSTEM_PROMPT = "你是一个客观的 AI Agent 评测裁判。请对比回答 A 与回答 B，判断哪一个更准确、完整且有据。"
            + "仅输出合法 JSON：{\"winner\":\"A|B|TIE\",\"reasoning\":\"<中文简明理由>\"}";

    private final ModelProfileService modelProfileService;
    private final LlmClient llmClient;

    public enum PairwiseWinner {
        CONTROL_WIN,
        TREATMENT_WIN,
        TIE
    }

    public record PairwiseResult(PairwiseWinner winner, String reasoning, boolean swapped) {
    }

    @Autowired
    public PairwiseJudgeService(ModelProfileService modelProfileService, LlmClient llmClient) {
        this.modelProfileService = modelProfileService;
        this.llmClient = llmClient;
    }

    public PairwiseResult judge(
            String judgeModelProfileId,
            String promptContext,
            String controlReply,
            String treatmentReply,
            String rubric) {
        boolean swapped = ThreadLocalRandom.current().nextBoolean();
        String first = swapped ? treatmentReply : controlReply;
        String second = swapped ? controlReply : treatmentReply;
        String userPrompt = "【任务背景】\n" + safe(promptContext)
                + "\n\n【评判标准】\n" + (rubric == null || rubric.isBlank() ? "准确性、完整性与依据充分性" : rubric)
                + "\n\n【回答 A】\n" + safe(first)
                + "\n\n【回答 B】\n" + safe(second);

        RuntimeModelProfile runtime = modelProfileService.resolveRuntimeCredentials(judgeModelProfileId);
        LlmRequest req = LlmRequest.builder()
                .messages(List.of(
                        LlmMessage.ofText(LlmRole.SYSTEM, SYSTEM_PROMPT),
                        LlmMessage.ofText(LlmRole.USER, userPrompt)))
                .maxTokens(512)
                .temperature(0.0)
                .timeoutSeconds(120)
                .totalTimeoutSeconds(120)
                .build();
        LlmCompleteResult completion = llmClient.complete(runtime, req);
        String raw = completion == null ? "" : completion.content();
        return parseResponse(raw, swapped);
    }

    private static PairwiseResult parseResponse(String raw, boolean swapped) {
        String trimmed = raw == null ? "" : raw.trim();
        int start = trimmed.indexOf('{');
        int end = trimmed.lastIndexOf('}');
        if (start >= 0 && end > start) {
            trimmed = trimmed.substring(start, end + 1);
        }
        try {
            JsonNode node = JSON.readTree(trimmed);
            String winner = node.path("winner").asText("TIE").trim().toUpperCase();
            String reasoning = node.path("reasoning").asText("");
            PairwiseWinner mapped = switch (winner) {
                case "A" -> swapped ? PairwiseWinner.TREATMENT_WIN : PairwiseWinner.CONTROL_WIN;
                case "B" -> swapped ? PairwiseWinner.CONTROL_WIN : PairwiseWinner.TREATMENT_WIN;
                default -> PairwiseWinner.TIE;
            };
            return new PairwiseResult(mapped, reasoning, swapped);
        } catch (Exception e) {
            return new PairwiseResult(PairwiseWinner.TIE, "裁判结果解析失败: " + e.getMessage(), swapped);
        }
    }

    private static String safe(String s) {
        return s == null ? "" : s;
    }
}
