package com.athena.run.model;

import com.athena.common.CommonUtils;
import com.athena.access.enums.VisibilityScope;
import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.fasterxml.jackson.databind.annotation.JsonNaming;
import java.util.List;
import java.util.Map;

/**
 * Run 持久化强类型 JSONB 快照与用量模型（映射 runs.skill_snapshot、tool_snapshot、usage）。
 */
public final class RunSnapshotModels {

    private RunSnapshotModels() {}

    /**
     * Run 创建时固化的技能目录与已选技能快照（映射 runs.skill_snapshot）。
     */
    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record RunSkillSnapshot(
            Integer version, List<String> selectedSkillIds, List<SkillSnapshotItem> skills) {

        public RunSkillSnapshot {
            selectedSkillIds = CommonUtils.copyNullableList(selectedSkillIds);
            skills = CommonUtils.copyNullableList(skills);
        }
    }

    /**
     * 技能快照中的单条技能摘要。
     */
    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record SkillSnapshotItem(
            String skillId,
            String slug,
            String name,
            String description,
            VisibilityScope scope,
            String versionId,
            String versionLabel,
            Boolean requiresApproval) {}

    /**
     * 子智能体 Run 的工具权限与任务摘要快照（映射 runs.tool_snapshot）。
     */
    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record RunToolSnapshot(
            List<String> allowedToolIds, Integer taskIndex, String taskSummary) {

        public RunToolSnapshot {
            allowedToolIds = CommonUtils.copyNullableList(allowedToolIds);
        }
    }

    /**
     * Run 累计 Token 用量记录（映射 runs.usage）。
     */
    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record RunUsage(
            Long inputTokens,
            Long outputTokens,
            Long totalTokens,
            Boolean complete,
            List<Map<String, Object>> attempts,
            Long answerTokens,
            Long compressionTokens,
            Long cachedInputTokens) {

        public static final RunUsage EMPTY =
                new RunUsage(null, null, null, null, null, null, null, null);

        public RunUsage {
            attempts = CommonUtils.copyNullableList(attempts);
        }

        public RunUsage(
                Long inputTokens,
                Long outputTokens,
                Long totalTokens,
                Boolean complete,
                List<Map<String, Object>> attempts,
                Long answerTokens,
                Long compressionTokens) {
            this(
                    inputTokens,
                    outputTokens,
                    totalTokens,
                    complete,
                    attempts,
                    answerTokens,
                    compressionTokens,
                    null);
        }

        public static RunUsage of(long inputTokens, long outputTokens, boolean complete) {
            return of(inputTokens, outputTokens, null, complete);
        }

        public static RunUsage of(
                long inputTokens, long outputTokens, Long cachedInputTokens, boolean complete) {
            return new RunUsage(
                    inputTokens,
                    outputTokens,
                    inputTokens + outputTokens,
                    complete,
                    List.of(),
                    null,
                    null,
                    cachedInputTokens);
        }

        @JsonIgnore
        public boolean isEmpty() {
            return inputTokens == null
                    && outputTokens == null
                    && totalTokens == null
                    && complete == null
                    && attempts == null
                    && answerTokens == null
                    && compressionTokens == null
                    && cachedInputTokens == null;
        }
    }

}
