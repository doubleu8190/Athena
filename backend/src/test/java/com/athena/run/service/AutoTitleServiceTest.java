package com.athena.run.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.athena.llm.model.LlmModels.ModelProfileResponse;
import com.athena.run.RunIntegrationTestSupport;
import com.athena.security.enums.UserRole;
import com.athena.security.model.AuthContext;
import com.athena.session.entity.SessionEntity;
import java.time.Instant;
import org.junit.jupiter.api.Test;

class AutoTitleServiceTest {

    @Test
    void sanitizesAndTruncatesTitleToAtMost20CharsAndUsesSetTitleIfEmpty() throws Exception {
        RunIntegrationTestSupport.withIsolatedPg(
                "run_autotitle",
                ctx -> {
                    Instant now = ctx.clock().instant();
                    AuthContext admin =
                            RunIntegrationTestSupport.seedUser(
                                    ctx.jdbc(), "usr_1", UserRole.SUPER_ADMIN, now);
                    ModelProfileResponse profile =
                            RunIntegrationTestSupport.seedDefaultModelProfile(ctx, admin, "GPT");
                    RunIntegrationTestSupport.seedSession(ctx.jdbc(), "ses_1", "usr_1", null, now);

                    ctx.openAiServer().enqueueText("《这是一个超过了二十个字的超级长中文对话标题测试》。");

                    ctx.autoTitleService()
                            .generateAndApplyTitle("usr_1", "ses_1", profile.id(), "请帮我写一个Java后端");

                    SessionEntity updated = ctx.sessionMapper().selectById("ses_1");
                    assertTrue(updated.getTitle().length() <= AutoTitleService.AUTO_TITLE_MAX_CHARS);
                    assertEquals("这是一个超过了二十个字的超级长中文对话标", updated.getTitle());
                    assertEquals(1, ctx.openAiServer().requestCount());
                });
    }

    @Test
    void doesNotOverwriteExistingManualTitle() throws Exception {
        RunIntegrationTestSupport.withIsolatedPg(
                "run_autotitle_manual",
                ctx -> {
                    Instant now = ctx.clock().instant();
                    AuthContext admin =
                            RunIntegrationTestSupport.seedUser(
                                    ctx.jdbc(), "usr_1", UserRole.SUPER_ADMIN, now);
                    ModelProfileResponse profile =
                            RunIntegrationTestSupport.seedDefaultModelProfile(ctx, admin, "GPT");
                    RunIntegrationTestSupport.seedSession(
                            ctx.jdbc(), "ses_2", "usr_1", "我的手工标题", now);

                    ctx.autoTitleService()
                            .generateAndApplyTitle("usr_1", "ses_2", profile.id(), "随便问点什么");

                    SessionEntity unchanged = ctx.sessionMapper().selectById("ses_2");
                    assertEquals("我的手工标题", unchanged.getTitle());
                    assertEquals(0, ctx.openAiServer().requestCount());
                });
    }
}
