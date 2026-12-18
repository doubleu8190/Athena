package com.athena.run.worker;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import com.athena.config.TestProperties;
import com.athena.config.properties.LlmProperties;
import com.athena.llm.client.OpenAiStreamingClient.UsageInfo;
import com.athena.run.entity.RunEntity;
import com.athena.run.model.RunModels.RunUsageResponse;
import com.athena.run.model.RunSnapshotModels.RunUsage;
import org.junit.jupiter.api.Test;

class RunExecutorPromptCacheTest {

    @Test
    void resolveEffectivePromptCacheKeyRespectsPromptCacheKeyEnabledFlag() {
        RunEntity run = new RunEntity();
        run.setMainPromptVersionId("spv_v12");

        // 默认关闭（含 null 配置兜底），不向 OpenAI 兼容网关透传 prompt_cache_key
        assertNull(RunExecutor.resolveEffectivePromptCacheKey(run, null));
        assertNull(RunExecutor.resolveEffectivePromptCacheKey(run, LlmProperties.defaults()));

        LlmProperties disabled = TestProperties.llm().promptCacheKeyEnabled(false).build();
        assertNull(RunExecutor.resolveEffectivePromptCacheKey(run, disabled));

        LlmProperties enabled = TestProperties.llm().promptCacheKeyEnabled(true).build();
        assertEquals("athena:main:spv_v12", RunExecutor.resolveEffectivePromptCacheKey(run, enabled));
    }

    @Test
    void resolvePromptCacheKeyCoversMainSubagentAndLengthCap() {
        assertNull(RunExecutor.resolvePromptCacheKey(null));

        RunEntity mainDefault = new RunEntity();
        assertEquals("athena:main:default", RunExecutor.resolvePromptCacheKey(mainDefault));

        RunEntity mainWithVersion = new RunEntity();
        mainWithVersion.setMainPromptVersionId("  spv_v12  ");
        assertEquals("athena:main:spv_v12", RunExecutor.resolvePromptCacheKey(mainWithVersion));

        RunEntity subagentProfile = new RunEntity();
        subagentProfile.setDepth(1);
        subagentProfile.setSubagentProfileId("sub_prof_1");
        subagentProfile.setSubagentSlug("researcher");
        assertEquals("athena:subagent:sub_prof_1", RunExecutor.resolvePromptCacheKey(subagentProfile));

        RunEntity subagentSlugOnly = new RunEntity();
        subagentSlugOnly.setDepth(1);
        subagentSlugOnly.setSubagentSlug("  code-reviewer  ");
        assertEquals("athena:subagent:code-reviewer", RunExecutor.resolvePromptCacheKey(subagentSlugOnly));

        RunEntity subagentDefault = new RunEntity();
        subagentDefault.setDepth(1);
        assertEquals("athena:subagent:default", RunExecutor.resolvePromptCacheKey(subagentDefault));

        RunEntity longVersion = new RunEntity();
        longVersion.setMainPromptVersionId("v_" + "a".repeat(80));
        String truncated = RunExecutor.resolvePromptCacheKey(longVersion);
        assertEquals(64, truncated.length());
        assertEquals("athena:main:v_" + "a".repeat(50), truncated);
    }

    @Test
    void usageAccumulatorTracksAndRestoresCachedInputTokensSafely() {
        RunEntity freshRun = new RunEntity();
        RunExecutor.UsageAccumulator acc = RunExecutor.UsageAccumulator.fromRun(freshRun, 0L);

        acc.record(new UsageInfo(100, 30, 130));
        RunUsage withoutCache = acc.toRunUsage();
        assertNull(withoutCache.cachedInputTokens());
        assertNull(RunUsageResponse.fromUsage(withoutCache, true).cachedInputTokens());

        acc.record(new UsageInfo(120, 40, 160, 96));
        acc.record(new UsageInfo(150, 25, 175, 120));
        RunUsage accumulated = acc.toRunUsage();
        assertEquals(370L, accumulated.inputTokens());
        assertEquals(95L, accumulated.outputTokens());
        assertEquals(216L, accumulated.cachedInputTokens());
        assertEquals(216, RunUsageResponse.fromUsage(accumulated, true).cachedInputTokens());

        // 从已持久化 RunUsage 恢复后继续累加
        RunEntity resumedRun = new RunEntity();
        resumedRun.setUsage(accumulated);
        RunExecutor.UsageAccumulator resumed = RunExecutor.UsageAccumulator.fromRun(resumedRun, 3L);
        resumed.record(new UsageInfo(50, 10, 60, 40));
        RunUsage afterResume = resumed.toRunUsage();
        assertEquals(420L, afterResume.inputTokens());
        assertEquals(105L, afterResume.outputTokens());
        assertEquals(256L, afterResume.cachedInputTokens());
    }
}
