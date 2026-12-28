package com.athena.conversation.context;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

public record WorkingContextView(
        Map<String, Object> workingLedger,
        List<ContextEpisode> episodes,
        long activeWindowStartSeq,
        long promptCacheAnchorSeq,
        int compactionCount,
        String lastCompactionStage) {

    public WorkingContextView {
        workingLedger = workingLedger == null
                ? Map.of()
                : Collections.unmodifiableMap(new LinkedHashMap<>(workingLedger));
        episodes = episodes == null ? List.of() : List.copyOf(episodes);
    }

    public static WorkingContextView empty() {
        return new WorkingContextView(Map.of(), List.of(), 0L, 0L, 0, null);
    }
}
