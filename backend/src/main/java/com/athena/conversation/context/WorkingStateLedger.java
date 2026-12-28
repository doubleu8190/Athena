package com.athena.conversation.context;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

public record WorkingStateLedger(
        String goal,
        List<String> completedSteps,
        List<String> activeConstraints,
        List<String> openQuestions,
        Map<String, String> keyEntities,
        long coveredThroughSeq,
        int episodeCount,
        long trimmedToSeq) {

    public WorkingStateLedger {
        goal = goal == null ? "" : goal;
        completedSteps = completedSteps == null ? List.of() : List.copyOf(completedSteps);
        activeConstraints = activeConstraints == null ? List.of() : List.copyOf(activeConstraints);
        openQuestions = openQuestions == null ? List.of() : List.copyOf(openQuestions);
        keyEntities = keyEntities == null ? Map.of() : Map.copyOf(keyEntities);
    }

    public static WorkingStateLedger empty() {
        return new WorkingStateLedger("", List.of(), List.of(), List.of(), Map.of(), 0L, 0, 0L);
    }

    public Map<String, Object> toMap() {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("goal", goal);
        map.put("completed_steps", completedSteps);
        map.put("active_constraints", activeConstraints);
        map.put("open_questions", openQuestions);
        map.put("key_entities", keyEntities);
        map.put("covered_through_seq", coveredThroughSeq);
        map.put("episode_count", episodeCount);
        if (trimmedToSeq > 0L) {
            map.put("trimmed_to_seq", trimmedToSeq);
        }
        return map;
    }

    @SuppressWarnings("unchecked")
    public static WorkingStateLedger fromMap(Map<String, Object> raw) {
        if (raw == null || raw.isEmpty()) {
            return empty();
        }
        String goal = raw.get("goal") instanceof String s ? s : "";
        List<String> completed = toStringList(raw.get("completed_steps"));
        List<String> constraints = toStringList(raw.get("active_constraints"));
        List<String> questions = toStringList(raw.get("open_questions"));
        Map<String, String> entities = new LinkedHashMap<>();
        if (raw.get("key_entities") instanceof Map<?, ?> m) {
            m.forEach((k, v) -> {
                if (k != null && v != null) {
                    entities.put(String.valueOf(k), String.valueOf(v));
                }
            });
        }
        long covered = raw.get("covered_through_seq") instanceof Number n ? n.longValue() : 0L;
        int epCount = raw.get("episode_count") instanceof Number n ? n.intValue() : 0;
        long trimmed = raw.get("trimmed_to_seq") instanceof Number n ? n.longValue() : 0L;
        return new WorkingStateLedger(
                goal, completed, constraints, questions, entities, covered, epCount, trimmed);
    }

    private static List<String> toStringList(Object raw) {
        if (!(raw instanceof List<?> list)) {
            return List.of();
        }
        List<String> out = new ArrayList<>(list.size());
        for (Object item : list) {
            if (item != null && !String.valueOf(item).isBlank()) {
                out.add(String.valueOf(item));
            }
        }
        return out;
    }
}
