package com.athena.llm.client;

import com.fasterxml.jackson.annotation.JsonSubTypes;
import com.fasterxml.jackson.annotation.JsonTypeInfo;

/**
 * 协议无关的统一消息内容片段，支持纯文本与 Base64 图像数据，并标注 Jackson 多态元数据供挂起快照持久化。
 */
@JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.PROPERTY, property = "type")
@JsonSubTypes({
    @JsonSubTypes.Type(value = LlmContentPart.TextPart.class, name = "text"),
    @JsonSubTypes.Type(value = LlmContentPart.ImageDataPart.class, name = "image_data")
})
public sealed interface LlmContentPart
        permits LlmContentPart.TextPart, LlmContentPart.ImageDataPart {

    record TextPart(String text) implements LlmContentPart {
        public TextPart {
            text = text != null ? text : "";
        }
    }

    record ImageDataPart(String mediaType, String base64Data) implements LlmContentPart {
        public ImageDataPart {
            mediaType = mediaType != null && !mediaType.isBlank() ? mediaType.strip() : "image/png";
            base64Data = base64Data != null ? base64Data : "";
        }
    }
}
