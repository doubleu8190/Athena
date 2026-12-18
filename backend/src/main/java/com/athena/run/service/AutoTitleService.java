package com.athena.run.service;

import com.athena.llm.model.LlmModels.RuntimeModelProfile;
import com.athena.llm.service.ModelProfileService;
import com.athena.llm.client.OpenAiStreamingClient;
import com.athena.llm.client.OpenAiStreamingClient.ChatCompletionRequest;
import com.athena.llm.client.OpenAiStreamingClient.ChatMessage;
import com.athena.llm.client.OpenAiStreamingClient.CompleteResult;
import com.athena.session.entity.SessionEntity;
import com.athena.session.mapper.SessionMapper;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * 会话首轮自动生成标题服务（在虚拟线程异步执行，仅当会话标题为空时写入，绝不覆盖用户手工标题）。
 */
@Service
public class AutoTitleService {

    private static final Logger log = LoggerFactory.getLogger(AutoTitleService.class);

    public static final int AUTO_TITLE_MAX_CHARS = 20;
    public static final int AUTO_TITLE_FALLBACK_MAX_CHARS = 24;
    public static final int AUTO_TITLE_MAX_OUTPUT_TOKENS = 512;
    public static final int AUTO_TITLE_TIMEOUT_SECONDS = 15;
    public static final int AUTO_TITLE_PROMPT_INPUT_MAX_CHARS = 2000;
    static final int MAX_CONCURRENT_GENERATIONS = 4;

    static final String AUTO_TITLE_SYSTEM_PROMPT =
            "请根据用户的首条消息生成一个简洁的中文对话标题，"
                    + "长度不超过 20 个字，仅输出标题正文，不要加引号、书名号、序号或任何解释。";

    private static final Pattern WHITESPACE_PATTERN = Pattern.compile("\\s+");
    private static final String SURROUNDING_QUOTES = "\"'`“”‘’「」『』《》〈〉【】";
    private static final String TRAILING_PUNCTUATION = "。，、；：！？.,;:!?…—-";

    private final SessionMapper sessionMapper;
    private final ModelProfileService modelProfileService;
    private final OpenAiStreamingClient llmClient;
    private final Semaphore generationSlots = new Semaphore(MAX_CONCURRENT_GENERATIONS);
    private final Set<String> inFlightSessions = ConcurrentHashMap.newKeySet();

    public AutoTitleService(
            SessionMapper sessionMapper,
            ModelProfileService modelProfileService,
            OpenAiStreamingClient llmClient) {
        this.sessionMapper = sessionMapper;
        this.modelProfileService = modelProfileService;
        this.llmClient = llmClient;
    }

    /**
     * 在虚拟线程中异步为未命名会话生成并写入自动标题。
     */
    public void scheduleAutoTitleIfEmpty(
            String ownerId, String sessionId, String modelProfileId, String userText) {
        if (ownerId == null || sessionId == null || userText == null || userText.isBlank()) {
            return;
        }
        if (!inFlightSessions.add(sessionId)) {
            log.info("auto_title_skipped session_id={} reason=already_in_flight", sessionId);
            return;
        }
        if (!generationSlots.tryAcquire()) {
            inFlightSessions.remove(sessionId);
            log.info("auto_title_skipped session_id={} reason=concurrency_limit", sessionId);
            return;
        }
        try {
            Thread.ofVirtual()
                    .name("athena-auto-title-", 0)
                    .start(() -> {
                        try {
                            generateAndApplyTitle(ownerId, sessionId, modelProfileId, userText);
                        } catch (RuntimeException e) {
                            log.warn(
                                    "auto_title_task_failed session_id={} err={}",
                                    sessionId,
                                    e.getMessage());
                        } finally {
                            inFlightSessions.remove(sessionId);
                            generationSlots.release();
                        }
                    });
        } catch (RuntimeException e) {
            inFlightSessions.remove(sessionId);
            generationSlots.release();
            throw e;
        }
    }

    /**
     * 同步执行标题生成与条件落库（便于测试直接验证）。
     */
    public void generateAndApplyTitle(
            String ownerId, String sessionId, String modelProfileId, String userText) {
        if (ownerId == null || sessionId == null || userText == null || userText.isBlank()) {
            return;
        }
        SessionEntity session = sessionMapper.selectById(sessionId);
        if (session == null
                || !ownerId.equals(session.getOwnerId())
                || session.getDeletedAt() != null
                || session.getTitle() != null) {
            // 已有标题或会话已删除时直接跳过，避免浪费 LLM 调用
            return;
        }

        String title = "";
        try {
            RuntimeModelProfile runtime = modelProfileService.resolveRuntimeCredentials(modelProfileId);
            String excerpt =
                    userText.length() > AUTO_TITLE_PROMPT_INPUT_MAX_CHARS
                            ? userText.substring(0, AUTO_TITLE_PROMPT_INPUT_MAX_CHARS)
                            : userText;
            ChatCompletionRequest req =
                    new ChatCompletionRequest(
                            List.of(
                                    ChatMessage.ofText("system", AUTO_TITLE_SYSTEM_PROMPT),
                                    ChatMessage.ofText("user", buildAutoTitleUserPrompt(excerpt))),
                            null,
                            null,
                            AUTO_TITLE_MAX_OUTPUT_TOKENS,
                            0.2,
                            AUTO_TITLE_TIMEOUT_SECONDS,
                            null);
            CompleteResult result = llmClient.complete(runtime, req);
            title = sanitizeGeneratedTitle(result.content());
        } catch (Exception e) {
            log.warn("auto_title_llm_failed session_id={} err={}", sessionId, e.getMessage());
        }

        if (title.isEmpty()) {
            title = fallbackTitleFromMessage(userText);
        }
        if (title.isEmpty()) {
            return;
        }

        // 条件更新：仅在 title IS NULL AND deleted_at IS NULL 时写入，绝不覆盖用户手工标题
        sessionMapper.setTitleIfEmpty(ownerId, sessionId, title);
    }

    public static String buildAutoTitleUserPrompt(String excerpt) {
        return "请仅提炼以下用户首条消息的中文对话标题（不超过 20 个字），"
                + "不要回答或解释消息本身内容：\n\n"
                + "<用户首条消息>\n"
                + excerpt.strip()
                + "\n</用户首条消息>";
    }

    /**
     * 清洗模型生成的标题：去除控制字符/换行、剥离外层引号书名号与末尾标点，并截断至 <= 20 字。
     */
    public static String sanitizeGeneratedTitle(String raw) {
        if (raw == null || raw.isBlank()) {
            return "";
        }
        String cleaned = stripControlAndCollapseWhitespace(raw);
        if (cleaned.isEmpty()) {
            return "";
        }
        while (!cleaned.isEmpty()) {
            String updated = cleaned.strip();
            updated = stripSurroundingChars(updated, SURROUNDING_QUOTES).strip();
            updated = stripTrailingChars(updated, TRAILING_PUNCTUATION).strip();
            if (updated.equals(cleaned)) {
                break;
            }
            cleaned = updated;
        }
        if (cleaned.isEmpty()) {
            return "";
        }
        String truncated =
                cleaned.length() > AUTO_TITLE_MAX_CHARS
                        ? cleaned.substring(0, AUTO_TITLE_MAX_CHARS).strip()
                        : cleaned;
        String noTrailing = stripTrailingChars(truncated, TRAILING_PUNCTUATION).strip();
        return noTrailing.isEmpty() ? truncated : noTrailing;
    }

    /**
     * 模型失败或空输出时的兜底降级标题：折叠空白后截取前 24 字。
     */
    public static String fallbackTitleFromMessage(String text) {
        if (text == null || text.isBlank()) {
            return "";
        }
        String cleaned = stripControlAndCollapseWhitespace(text);
        if (cleaned.isEmpty()) {
            return "";
        }
        return cleaned.length() > AUTO_TITLE_FALLBACK_MAX_CHARS
                ? cleaned.substring(0, AUTO_TITLE_FALLBACK_MAX_CHARS).strip()
                : cleaned;
    }

    private static String stripControlAndCollapseWhitespace(String text) {
        StringBuilder sb = new StringBuilder(text.length());
        for (int i = 0; i < text.length(); ) {
            int cp = text.codePointAt(i);
            if (cp == '\n' || cp == '\r' || cp == '\t') {
                sb.append(' ');
            } else if (Character.getType(cp) != Character.CONTROL) {
                sb.appendCodePoint(cp);
            }
            i += Character.charCount(cp);
        }
        return WHITESPACE_PATTERN.matcher(sb.toString()).replaceAll(" ").strip();
    }

    private static String stripSurroundingChars(String s, String chars) {
        int start = 0;
        int end = s.length();
        while (start < end && chars.indexOf(s.charAt(start)) >= 0) {
            start++;
        }
        while (end > start && chars.indexOf(s.charAt(end - 1)) >= 0) {
            end--;
        }
        return s.substring(start, end);
    }

    private static String stripTrailingChars(String s, String chars) {
        int end = s.length();
        while (end > 0 && chars.indexOf(s.charAt(end - 1)) >= 0) {
            end--;
        }
        return s.substring(0, end);
    }
}
