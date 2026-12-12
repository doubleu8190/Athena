package com.athena.message.model;

import com.athena.message.enums.ToolResultStatus;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonSubTypes;
import com.fasterxml.jackson.annotation.JsonTypeInfo;
import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.fasterxml.jackson.databind.annotation.JsonNaming;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 会话消息（conversation_messages.parts）与执行轨迹消息（execution_messages.parts）的多态内容块契约。
 *
 * <p>
 * 通过 Jackson {@code type} 判别字段进行多态序列化与反序列化；遇到未知或历史遗留 {@code type}
 * 时回落为 {@link UnknownPart}，避免在数据库读取阶段抛出 {@code SQLException} 导致误报 503，
 * 而是由 {@link MessageModels#projectParts(List)} 统一返回 422
 * {@code stored_message_invalid}。
 */
@JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.PROPERTY, property = "type", defaultImpl = MessagePart.UnknownPart.class)
@JsonSubTypes({
        @JsonSubTypes.Type(value = MessagePart.TextPart.class, name = "text"),
        @JsonSubTypes.Type(value = MessagePart.FileRefPart.class, name = "file_ref"),
        @JsonSubTypes.Type(value = MessagePart.ToolCallPart.class, name = "tool_call"),
        @JsonSubTypes.Type(value = MessagePart.ToolResultPart.class, name = "tool_result"),
        @JsonSubTypes.Type(value = MessagePart.ToolCallsPart.class, name = "tool_calls")
})
public sealed interface MessagePart
        permits MessagePart.TextPart,
        MessagePart.FileRefPart,
        MessagePart.ToolCallPart,
        MessagePart.ToolResultPart,
        MessagePart.ToolCallsPart,
        MessagePart.UnknownPart {

    static TextPart text(String text) {
        return new TextPart(text != null ? text : "");
    }

    static List<MessagePart> textParts(String text) {
        return List.of(text(text));
    }

    static ToolCallsPart toolCalls(List<OpenAiToolCall> toolCalls) {
        return new ToolCallsPart(toolCalls != null ? List.copyOf(toolCalls) : List.of());
    }

    /** 文本内容块。 */
    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    record TextPart(String text) implements MessagePart {
    }

    /** 会话文件引用内容块。 */
    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    record FileRefPart(String fileId, String filename, String mimeType, Long sizeBytes)
            implements MessagePart {
    }

    /** 面向前端展示的单条工具调用内容块。 */
    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    record ToolCallPart(String toolCallId, String name, Map<String, Object> arguments)
            implements MessagePart {
    }

    /** 面向前端展示的工具执行结果及产物引用内容块。 */
    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    record ToolResultPart(
            String toolCallId, ToolResultStatus status, String output, List<ArtifactRef> artifacts)
            implements MessagePart {
    }

    /** 工具结果中引用的产物文件元数据（sizeBytes 可空以便反序列化后由 projectParts 校验 422）。 */
    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    record ArtifactRef(
            String fileId, String filename, String label, String mimeType, Long sizeBytes) {
    }

    /** 内部 execution_messages 专用的 OpenAI 兼容批量工具调用内容块，不对外投影。 */
    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    record ToolCallsPart(List<OpenAiToolCall> toolCalls) implements MessagePart {
    }

    /** OpenAI 兼容格式的工具调用条目。 */
    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    record OpenAiToolCall(String id, String type, OpenAiFunctionCall function) {

        public static OpenAiToolCall function(String id, String name, String arguments) {
            return new OpenAiToolCall(id, "function", new OpenAiFunctionCall(name, arguments));
        }

        public Map<String, Object> toMap() {
            Map<String, Object> map = new LinkedHashMap<>();
            if (id != null) {
                map.put("id", id);
            }
            map.put("type", type != null ? type : "function");
            if (function != null) {
                Map<String, Object> fn = new LinkedHashMap<>();
                if (function.name() != null) {
                    fn.put("name", function.name());
                }
                if (function.arguments() != null) {
                    fn.put("arguments", function.arguments());
                }
                map.put("function", fn);
            }
            return map;
        }
    }

    /** OpenAI 兼容格式的函数名与参数 JSON 字符串。 */
    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    record OpenAiFunctionCall(String name, String arguments) {
    }

    /** 未知或非法 type 的反序列化兜底类型，由 projectParts 统一拒绝并返回 422。 */
    @JsonIgnoreProperties(ignoreUnknown = true)
    record UnknownPart() implements MessagePart {
    }
}
