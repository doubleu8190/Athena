package com.athena.graph.context;

import com.athena.common.execution.ExecutionControl;
import com.athena.llm.client.LlmClient;
import com.athena.llm.client.LlmMessage;
import com.athena.llm.client.LlmRequest;
import com.athena.llm.client.LlmRole;
import com.athena.llm.client.LlmStreamListener;
import com.athena.llm.client.LlmStreamResult;
import com.athena.llm.model.LlmModels.RuntimeModelProfile;
import java.util.List;
import java.util.Objects;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class LlmEpisodeSummarizer implements EpisodeSummarizer {

    private static final Logger log = LoggerFactory.getLogger(LlmEpisodeSummarizer.class);
    private static final String SYSTEM_PROMPT = "请将给定历史对话片段压缩为简洁准确的中文事实摘要，保留关键实体标识、数值、决策与未完成事项。仅输出摘要正文。";

    private final LlmClient llmClient;
    private final RuntimeModelProfile modelProfile;
    private final int maxTokens;

    public LlmEpisodeSummarizer(LlmClient llmClient, RuntimeModelProfile modelProfile) {
        this(llmClient, modelProfile, 1024);
    }

    public LlmEpisodeSummarizer(
            LlmClient llmClient, RuntimeModelProfile modelProfile, int maxTokens) {
        this.llmClient = Objects.requireNonNull(llmClient, "llmClient");
        this.modelProfile = Objects.requireNonNull(modelProfile, "modelProfile");
        this.maxTokens = Math.max(128, maxTokens);
    }

    @Override
    public String summarize(List<CanonicalHistoryEntry> entries) {
        if (entries == null || entries.isEmpty()) {
            return "";
        }
        String rawTranscript = EpisodeSummarizer.DETERMINISTIC.summarize(entries);
        try {
            LlmRequest request = LlmRequest.builder()
                    .messages(List.of(
                            LlmMessage.ofText(LlmRole.SYSTEM, SYSTEM_PROMPT),
                            LlmMessage.ofText(LlmRole.USER, rawTranscript)))
                    .maxTokens(maxTokens)
                    .temperature(0.0)
                    .timeoutSeconds(Math.max(5, modelProfile.requestTimeoutSeconds()))
                    .build();
            LlmStreamResult result = llmClient.stream(
                    modelProfile, request, new LlmStreamListener() {
                    }, ExecutionControl.NONE);
            String summary = result != null && result.content() != null
                    ? result.content().trim()
                    : "";
            return summary.isEmpty() ? rawTranscript : summary;
        } catch (Exception e) {
            log.warn("llm_episode_summarizer_fallback err={}", e.getMessage());
            return rawTranscript;
        }
    }
}
