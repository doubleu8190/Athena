package com.athena.conversation.context;

import com.athena.config.JacksonConfig;
import com.athena.graph.core.GraphCheckpointException;
import com.athena.graph.core.JacksonJsonStateCodec;
import com.athena.graph.core.StateUpcaster;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import org.springframework.stereotype.Component;

@Component
public final class WorkingContextViewV1ToV2Upcaster implements StateUpcaster {

    private static final ObjectMapper MAPPER = JacksonConfig.sharedJsonMapper();

    @Override
    public String codecId() {
        return JacksonJsonStateCodec.defaultCodecId(WorkingContextView.class);
    }

    @Override
    public int sourceSchemaVersion() {
        return 1;
    }

    @Override
    public int targetSchemaVersion() {
        return 2;
    }

    @Override
    public byte[] upcast(byte[] rawBytes) {
        try {
            JsonNode root = MAPPER.readTree(rawBytes);
            if (!(root instanceof ObjectNode obj)) {
                return rawBytes;
            }
            ObjectNode ledger = obj.has("workingLedger") && obj.get("workingLedger").isObject()
                    ? (ObjectNode) obj.get("workingLedger")
                    : obj.putObject("workingLedger");
            if (!ledger.has("goal")) {
                ledger.put("goal", "");
            }
            if (!ledger.has("completed_steps")) {
                ledger.putArray("completed_steps");
            }
            if (!ledger.has("active_constraints")) {
                ledger.putArray("active_constraints");
            }
            if (!ledger.has("open_questions")) {
                ledger.putArray("open_questions");
            }
            if (!ledger.has("key_entities")) {
                ledger.putObject("key_entities");
            }
            return MAPPER.writeValueAsBytes(obj);
        } catch (IOException e) {
            throw new GraphCheckpointException("Failed to upcast WorkingContextView v1->v2", e);
        }
    }
}
