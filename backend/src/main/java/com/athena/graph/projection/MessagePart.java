package com.athena.graph.projection;

import com.fasterxml.jackson.annotation.JsonAnyGetter;
import com.fasterxml.jackson.annotation.JsonAnySetter;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import java.util.LinkedHashMap;
import java.util.Map;

@JsonIgnoreProperties(ignoreUnknown = true)
@JsonInclude(JsonInclude.Include.NON_NULL)
public final class MessagePart {

    @JsonProperty("type")
    private String type;

    @JsonProperty("text")
    private String text;

    @JsonProperty("interrupt_id")
    private String interruptId;

    @JsonProperty("interrupt_type")
    private String interruptType;

    @JsonProperty("payload")
    private Map<String, Object> payload;

    @JsonProperty("editable_schema")
    private Map<String, Object> editableSchema;

    private Map<String, Object> extra = new LinkedHashMap<>();

    public MessagePart() {
    }

    public static MessagePart text(String text) {
        MessagePart part = new MessagePart();
        part.type = "text";
        part.text = text;
        return part;
    }

    public String getType() {
        return type;
    }

    public String getText() {
        return text;
    }

    public String getInterruptId() {
        return interruptId;
    }

    public String getInterruptType() {
        return interruptType;
    }

    public Map<String, Object> getPayload() {
        return payload;
    }

    public Map<String, Object> getEditableSchema() {
        return editableSchema;
    }

    @JsonAnyGetter
    public Map<String, Object> getExtra() {
        return extra;
    }

    @JsonAnySetter
    public void setExtra(String key, Object value) {
        this.extra.put(key, value);
    }

    public Map<String, Object> toMap() {
        Map<String, Object> out = new LinkedHashMap<>(extra);
        if (type != null) {
            out.put("type", type);
        }
        if (text != null) {
            out.put("text", text);
        }
        if (interruptId != null) {
            out.put("interrupt_id", interruptId);
        }
        if (interruptType != null) {
            out.put("interrupt_type", interruptType);
        }
        if (payload != null) {
            out.put("payload", payload);
        }
        if (editableSchema != null) {
            out.put("editable_schema", editableSchema);
        }
        return out;
    }

    @SuppressWarnings("unchecked")
    public static MessagePart fromMap(Map<String, Object> raw) {
        if (raw == null || raw.isEmpty()) {
            return new MessagePart();
        }
        MessagePart part = new MessagePart();
        part.type = raw.get("type") instanceof String s ? s : null;
        part.text = raw.get("text") instanceof String s ? s : null;
        part.interruptId = raw.get("interrupt_id") instanceof String s ? s : null;
        part.interruptType = raw.get("interrupt_type") instanceof String s ? s : null;
        part.payload = raw.get("payload") instanceof Map<?, ?> m ? (Map<String, Object>) m : null;
        part.editableSchema = raw.get("editable_schema") instanceof Map<?, ?> m ? (Map<String, Object>) m : null;
        Map<String, Object> remaining = new LinkedHashMap<>(raw);
        remaining.remove("type");
        remaining.remove("text");
        remaining.remove("interrupt_id");
        remaining.remove("interrupt_type");
        remaining.remove("payload");
        remaining.remove("editable_schema");
        part.extra = remaining;
        return part;
    }
}
