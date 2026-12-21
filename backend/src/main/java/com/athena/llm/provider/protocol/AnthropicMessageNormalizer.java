package com.athena.llm.provider.protocol;

import com.anthropic.core.JsonValue;
import com.anthropic.models.messages.Base64ImageSource;
import com.anthropic.models.messages.CacheControlEphemeral;
import com.anthropic.models.messages.ContentBlockParam;
import com.anthropic.models.messages.ImageBlockParam;
import com.anthropic.models.messages.MessageCreateParams;
import com.anthropic.models.messages.MessageParam;
import com.anthropic.models.messages.TextBlockParam;
import com.anthropic.models.messages.Tool;
import com.anthropic.models.messages.ToolResultBlockParam;
import com.anthropic.models.messages.ToolUseBlockParam;
import com.athena.llm.client.LlmContentPart;
import com.athena.llm.client.LlmJsonSchemaFormat;
import com.athena.llm.client.LlmMessage;
import com.athena.llm.client.LlmRole;
import com.athena.llm.client.LlmToolCall;
import com.athena.llm.client.LlmToolDefinition;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Anthropic Messages 协议消息与工具定义转换与规范化辅助类：
 * 负责 system 合并、responseFormat 约束注入、相邻同角色合并、孤立 tool_result/未配对 tool_use 兜底与首条 user 补齐。
 */
final class AnthropicMessageNormalizer {

    private static final String EMPTY_PLACEHOLDER = "(empty)";
    private static final String LEADING_USER_PLACEHOLDER = "Continue.";
    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {
    };

    private final ObjectMapper objectMapper;

    AnthropicMessageNormalizer(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    /**
     * 提取并合并全部 SYSTEM 消息，并按需附加 JSON Schema 输出约束。
     */
    String buildSystemPrompt(List<LlmMessage> messages, LlmJsonSchemaFormat responseFormat) {
        StringBuilder sb = new StringBuilder();
        if (messages != null) {
            for (LlmMessage msg : messages) {
                if (msg != null && msg.role() == LlmRole.SYSTEM) {
                    String text = msg.plainText();
                    if (!text.isBlank()) {
                        if (!sb.isEmpty()) {
                            sb.append("\n\n");
                        }
                        sb.append(text);
                    }
                }
            }
        }
        if (responseFormat != null) {
            if (!sb.isEmpty()) {
                sb.append("\n\n");
            }
            sb.append("You must respond with a single valid JSON object only, without Markdown code fences or extra prose.");
            sb.append("\nTarget JSON Schema (name=").append(responseFormat.name()).append("):\n");
            sb.append(serializeJsonSafely(responseFormat.schema()));
        }
        return sb.toString();
    }

    void applySystemPrompt(MessageCreateParams.Builder builder, String systemPrompt) {
        if (systemPrompt == null || systemPrompt.isBlank()) {
            return;
        }
        TextBlockParam systemBlock = TextBlockParam.builder()
                .text(systemPrompt)
                .cacheControl(CacheControlEphemeral.builder().build())
                .build();
        builder.systemOfTextBlockParams(List.of(systemBlock));
    }

    void applyMessages(MessageCreateParams.Builder builder, List<LlmMessage> messages) {
        List<Turn> turns = mergeSameRoleTurns(messages);
        sanitizeToolPairing(turns);
        if (turns.isEmpty() || !turns.get(0).isUser) {
            Turn leadingUser = new Turn(true);
            leadingUser.blocks.add(new BlockEntry(
                    BlockKind.TEXT, null, textBlock(LEADING_USER_PLACEHOLDER)));
            turns.add(0, leadingUser);
        }
        for (Turn turn : turns) {
            List<ContentBlockParam> params = toNonEmptyBlockParams(turn.blocks);
            MessageParam messageParam = turn.isUser
                    ? MessageParam.ofUserOfContentBlockParams(params)
                    : MessageParam.ofAssistantOfContentBlockParams(params);
            builder.addMessage(messageParam);
        }
    }

    List<Tool> buildTools(List<LlmToolDefinition> definitions) {
        if (definitions == null || definitions.isEmpty()) {
            return List.of();
        }
        List<Tool> tools = new ArrayList<>(definitions.size());
        for (int i = 0; i < definitions.size(); i++) {
            LlmToolDefinition def = definitions.get(i);
            Tool.Builder tb = Tool.builder()
                    .name(def.name())
                    .description(def.description())
                    .inputSchema(buildInputSchema(def.inputSchema()));
            if (i == definitions.size() - 1) {
                tb.cacheControl(CacheControlEphemeral.builder().build());
            }
            tools.add(tb.build());
        }
        return tools;
    }

    private Tool.InputSchema buildInputSchema(Map<String, Object> rawSchema) {
        Tool.InputSchema.Builder sb = Tool.InputSchema.builder();
        if (rawSchema == null || rawSchema.isEmpty()) {
            return sb.build();
        }
        Object propsObj = rawSchema.get("properties");
        if (propsObj instanceof Map<?, ?> propsMap) {
            Tool.InputSchema.Properties.Builder pb = Tool.InputSchema.Properties.builder();
            for (Map.Entry<?, ?> entry : propsMap.entrySet()) {
                if (entry.getKey() != null) {
                    pb.putAdditionalProperty(
                            String.valueOf(entry.getKey()), JsonValue.from(entry.getValue()));
                }
            }
            sb.properties(pb.build());
        }
        Object reqObj = rawSchema.get("required");
        if (reqObj instanceof List<?> reqList) {
            List<String> required = new ArrayList<>(reqList.size());
            for (Object item : reqList) {
                if (item != null) {
                    required.add(String.valueOf(item));
                }
            }
            sb.required(required);
        }
        for (Map.Entry<String, Object> entry : rawSchema.entrySet()) {
            String key = entry.getKey();
            if (key == null
                    || "type".equals(key)
                    || "properties".equals(key)
                    || "required".equals(key)) {
                continue;
            }
            sb.putAdditionalProperty(key, JsonValue.from(entry.getValue()));
        }
        return sb.build();
    }

    private List<Turn> mergeSameRoleTurns(List<LlmMessage> messages) {
        List<Turn> turns = new ArrayList<>();
        if (messages == null) {
            return turns;
        }
        for (LlmMessage msg : messages) {
            if (msg == null || msg.role() == LlmRole.SYSTEM) {
                continue;
            }
            boolean isUser = msg.role() != LlmRole.ASSISTANT;
            List<BlockEntry> entries = convertMessageBlocks(msg);
            if (entries.isEmpty()) {
                entries.add(new BlockEntry(
                        BlockKind.TEXT, null, textBlock(EMPTY_PLACEHOLDER)));
            }
            if (!turns.isEmpty() && turns.get(turns.size() - 1).isUser == isUser) {
                turns.get(turns.size() - 1).blocks.addAll(entries);
            } else {
                Turn turn = new Turn(isUser);
                turn.blocks.addAll(entries);
                turns.add(turn);
            }
        }
        return turns;
    }

    private List<BlockEntry> convertMessageBlocks(LlmMessage msg) {
        List<BlockEntry> entries = new ArrayList<>();
        if (msg.role() == LlmRole.TOOL) {
            String toolId = msg.toolCallId() != null ? msg.toolCallId().strip() : "";
            String text = msg.plainText();
            if (toolId.isEmpty()) {
                entries.add(new BlockEntry(
                        BlockKind.TEXT,
                        null,
                        textBlock(text.isEmpty() ? EMPTY_PLACEHOLDER : text)));
            } else {
                ToolResultBlockParam resultParam = ToolResultBlockParam.builder()
                        .toolUseId(toolId)
                        .content(text)
                        .build();
                entries.add(new BlockEntry(
                        BlockKind.TOOL_RESULT,
                        toolId,
                        ContentBlockParam.ofToolResult(resultParam),
                        text));
            }
            return entries;
        }

        for (LlmContentPart part : msg.parts()) {
            if (part instanceof LlmContentPart.TextPart textPart) {
                if (!textPart.text().isEmpty()) {
                    entries.add(new BlockEntry(
                            BlockKind.TEXT, null, textBlock(textPart.text())));
                }
            } else if (part instanceof LlmContentPart.ImageDataPart img && msg.role() == LlmRole.USER) {
                Base64ImageSource source = Base64ImageSource.builder()
                        .mediaType(Base64ImageSource.MediaType.of(img.mediaType()))
                        .data(img.base64Data())
                        .build();
                ImageBlockParam imageBlock = ImageBlockParam.builder()
                        .source(source)
                        .build();
                entries.add(new BlockEntry(
                        BlockKind.IMAGE, null, ContentBlockParam.ofImage(imageBlock)));
            }
        }

        if (msg.role() == LlmRole.ASSISTANT) {
            for (LlmToolCall tc : msg.toolCalls()) {
                String callId = tc.id() != null && !tc.id().isBlank() ? tc.id().strip() : "tool_call";
                ToolUseBlockParam useParam = ToolUseBlockParam.builder()
                        .id(callId)
                        .name(tc.name())
                        .input(parseToolUseInput(tc.argumentsJson()))
                        .build();
                entries.add(new BlockEntry(
                        BlockKind.TOOL_USE,
                        callId,
                        ContentBlockParam.ofToolUse(useParam),
                        tc.name() + "(" + tc.argumentsJson() + ")"));
            }
        }
        return entries;
    }

    private void sanitizeToolPairing(List<Turn> turns) {
        for (int i = 0; i < turns.size(); i++) {
            Turn current = turns.get(i);
            if (current.isUser) {
                Set<String> prevToolUseIds = (i > 0 && !turns.get(i - 1).isUser)
                        ? collectIds(turns.get(i - 1), BlockKind.TOOL_USE)
                        : Set.of();
                downgradeUnmatchedBlocks(current, BlockKind.TOOL_RESULT, prevToolUseIds);
            } else {
                Set<String> nextToolResultIds = (i + 1 < turns.size() && turns.get(i + 1).isUser)
                        ? collectIds(turns.get(i + 1), BlockKind.TOOL_RESULT)
                        : Set.of();
                downgradeUnmatchedBlocks(current, BlockKind.TOOL_USE, nextToolResultIds);
            }
        }
    }

    private static Set<String> collectIds(Turn turn, BlockKind kind) {
        Set<String> ids = new LinkedHashSet<>();
        for (BlockEntry entry : turn.blocks) {
            if (entry.kind == kind && entry.toolId != null && !entry.toolId.isBlank()) {
                ids.add(entry.toolId);
            }
        }
        return ids;
    }

    private static void downgradeUnmatchedBlocks(
            Turn turn, BlockKind kind, Set<String> allowedIds) {
        for (int i = 0; i < turn.blocks.size(); i++) {
            BlockEntry entry = turn.blocks.get(i);
            if (entry.kind == kind && !allowedIds.contains(entry.toolId)) {
                String fallbackText = entry.fallbackText != null && !entry.fallbackText.isBlank()
                        ? entry.fallbackText
                        : EMPTY_PLACEHOLDER;
                turn.blocks.set(
                        i, new BlockEntry(BlockKind.TEXT, null, textBlock(fallbackText)));
            }
        }
    }

    private static List<ContentBlockParam> toNonEmptyBlockParams(List<BlockEntry> entries) {
        List<ContentBlockParam> params = new ArrayList<>(Math.max(1, entries.size()));
        for (BlockEntry entry : entries) {
            params.add(entry.param);
        }
        if (params.isEmpty()) {
            params.add(textBlock(EMPTY_PLACEHOLDER));
        }
        return params;
    }

    private static ContentBlockParam textBlock(String text) {
        return ContentBlockParam.ofText(TextBlockParam.builder().text(text).build());
    }

    ToolUseBlockParam.Input parseToolUseInput(String argumentsJson) {
        ToolUseBlockParam.Input.Builder builder = ToolUseBlockParam.Input.builder();
        if (argumentsJson == null || argumentsJson.isBlank()) {
            return builder.build();
        }
        try {
            JsonNode node = objectMapper.readTree(argumentsJson);
            if (node == null || !node.isObject()) {
                return builder.build();
            }
            Map<String, Object> map = objectMapper.convertValue(node, MAP_TYPE);
            for (Map.Entry<String, Object> entry : map.entrySet()) {
                if (entry.getKey() != null) {
                    builder.putAdditionalProperty(entry.getKey(), JsonValue.from(entry.getValue()));
                }
            }
        } catch (Exception ignored) {
            return ToolUseBlockParam.Input.builder().build();
        }
        return builder.build();
    }

    private String serializeJsonSafely(Map<String, Object> value) {
        try {
            return objectMapper.writeValueAsString(value);
        } catch (Exception e) {
            return "{}";
        }
    }

    private enum BlockKind {
        TEXT,
        IMAGE,
        TOOL_USE,
        TOOL_RESULT
    }

    private static final class Turn {
        final boolean isUser;
        final List<BlockEntry> blocks = new ArrayList<>();

        Turn(boolean isUser) {
            this.isUser = isUser;
        }
    }

    private static final class BlockEntry {
        final BlockKind kind;
        final String toolId;
        final ContentBlockParam param;
        final String fallbackText;

        BlockEntry(BlockKind kind, String toolId, ContentBlockParam param) {
            this(kind, toolId, param, null);
        }

        BlockEntry(BlockKind kind, String toolId, ContentBlockParam param, String fallbackText) {
            this.kind = kind;
            this.toolId = toolId;
            this.param = param;
            this.fallbackText = fallbackText;
        }
    }
}
