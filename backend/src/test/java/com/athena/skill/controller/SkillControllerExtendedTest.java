package com.athena.skill.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.athena.config.JacksonConfig;
import com.athena.security.enums.UserRole;
import com.athena.security.filter.AuthPrecheckFilter;
import com.athena.security.model.AuthContext;
import com.athena.skill.SkillIntegrationTestSupport;
import com.athena.skill.entity.SkillEntity;
import com.athena.skill.entity.SkillVersionEntity;
import com.fasterxml.jackson.databind.JsonNode;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.web.servlet.MvcResult;

class SkillControllerExtendedTest {

    @TempDir Path tempDir;

    @Test
    void exercisesAll21SkillEndpointsAgainstRealPgAndMinio() throws Exception {
        SkillIntegrationTestSupport.withIsolatedPgAndMinio(
                "skill_ctrl_ext",
                props -> props.setTempRoot(tempDir.toString()),
                ctx -> {
                    Instant now = SkillIntegrationTestSupport.DEFAULT_NOW;
                    AuthContext auth =
                            SkillIntegrationTestSupport.seedUser(
                                    ctx.jdbc(), "u1", UserRole.SUPER_ADMIN, now);
                    SkillIntegrationTestSupport.seedDepartment(
                            ctx.jdbc(), "dept_1", "研发部", null, now);
                    SkillIntegrationTestSupport.seedSessionAndRunToolCall(
                            ctx.jdbc(), "u1", "sess_1", "run_1", "call_1", now);

                    // 1-8. 用户目录与个人 Markdown 技能端点
                    ctx.mockMvc()
                            .perform(
                                    get("/api/v1/skills")
                                            .requestAttr(
                                                    AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, auth))
                            .andExpect(status().isOk());
                    ctx.mockMvc()
                            .perform(
                                    get("/api/v1/me/skills")
                                            .requestAttr(
                                                    AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, auth))
                            .andExpect(status().isOk());
                    ctx.mockMvc()
                            .perform(
                                    multipart("/api/v1/me/skills/parse")
                                            .file(
                                                    new MockMultipartFile(
                                                            "file",
                                                            "s.md",
                                                            "text/markdown",
                                                            "# Guide".getBytes(StandardCharsets.UTF_8)))
                                            .requestAttr(
                                                    AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, auth))
                            .andExpect(status().isOk());

                    String personalJson =
                            ctx.mockMvc()
                                    .perform(
                                            post("/api/v1/me/skills")
                                                    .requestAttr(
                                                            AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR,
                                                            auth)
                                                    .header("Idempotency-Key", "k1")
                                                    .contentType(MediaType.APPLICATION_JSON)
                                                    .content(
                                                            "{\"name\":\"N\",\"description\":\"D\",\"guide\":\"G\"}"))
                                    .andExpect(status().isCreated())
                                    .andReturn()
                                    .getResponse()
                                    .getContentAsString();
                    String personalId =
                            JacksonConfig.sharedJsonMapper()
                                    .readTree(personalJson)
                                    .get("id")
                                    .asText();

                    ctx.mockMvc()
                            .perform(
                                    get("/api/v1/me/skills/" + personalId)
                                            .requestAttr(
                                                    AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, auth))
                            .andExpect(status().isOk());
                    ctx.mockMvc()
                            .perform(
                                    post("/api/v1/me/skills/" + personalId + "/versions")
                                            .requestAttr(
                                                    AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, auth)
                                            .header("Idempotency-Key", "k2")
                                            .contentType(MediaType.APPLICATION_JSON)
                                            .content(
                                                    "{\"name\":\"N2\",\"description\":\"D2\",\"guide\":\"G2\",\"expected_version\":1}"))
                            .andExpect(status().isCreated());
                    ctx.mockMvc()
                            .perform(
                                    patch("/api/v1/me/skills/" + personalId)
                                            .requestAttr(
                                                    AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, auth)
                                            .contentType(MediaType.APPLICATION_JSON)
                                            .content(
                                                    "{\"enabled\":false,\"expected_version\":2}"))
                            .andExpect(status().isOk());
                    ctx.mockMvc()
                            .perform(
                                    delete("/api/v1/me/skills/" + personalId)
                                            .param("expected_version", "3")
                                            .requestAttr(
                                                    AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, auth))
                            .andExpect(status().isNoContent());

                    // 9-19. 管理端技能包、Markdown、版本分页、配置与删除端点
                    ctx.mockMvc()
                            .perform(
                                    get("/api/v1/admin/skills")
                                            .requestAttr(
                                                    AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, auth))
                            .andExpect(status().isOk());

                    byte[] zipBytes =
                            SkillIntegrationTestSupport.buildZip(
                                    Map.of(
                                            "SKILL.md",
                                            """
                                            ---
                                            slug: pkg-all
                                            name: Pkg Skill
                                            description: Desc
                                            scripts:
                                              - path: scripts/echo.sh
                                                label: Echo
                                                purpose: Test
                                                parameters:
                                                  type: object
                                            ---
                                            # Guide
                                            """,
                                            "scripts/echo.sh",
                                            "#!/usr/bin/env bash\necho controller_log_ok\n"));
                    String pkgJson =
                            ctx.mockMvc()
                                    .perform(
                                            multipart("/api/v1/admin/skills/import")
                                                    .file(
                                                            new MockMultipartFile(
                                                                    "package",
                                                                    "p.zip",
                                                                    "application/zip",
                                                                    zipBytes))
                                                    .header("Idempotency-Key", "k3")
                                                    .requestAttr(
                                                            AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR,
                                                            auth))
                                    .andExpect(status().isCreated())
                                    .andReturn()
                                    .getResponse()
                                    .getContentAsString();
                    JsonNode pkgNode = JacksonConfig.sharedJsonMapper().readTree(pkgJson);
                    String pkgId = pkgNode.get("id").asText();
                    String pkgVerId = pkgNode.get("current_version_id").asText();

                    ctx.mockMvc()
                            .perform(
                                    multipart("/api/v1/admin/skills/" + pkgId + "/versions")
                                            .file(
                                                    new MockMultipartFile(
                                                            "package",
                                                            "p2.zip",
                                                            "application/zip",
                                                            zipBytes))
                                            .header("Idempotency-Key", "k5")
                                            .requestAttr(
                                                    AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, auth))
                            .andExpect(status().isCreated());

                    ctx.mockMvc()
                            .perform(
                                    multipart("/api/v1/admin/skills/parse-markdown")
                                            .file(
                                                    new MockMultipartFile(
                                                            "file",
                                                            "s.md",
                                                            "text/markdown",
                                                            "# Guide".getBytes(StandardCharsets.UTF_8)))
                                            .requestAttr(
                                                    AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, auth))
                            .andExpect(status().isOk());

                    String adminMdJson =
                            ctx.mockMvc()
                                    .perform(
                                            post("/api/v1/admin/skills/markdown")
                                                    .requestAttr(
                                                            AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR,
                                                            auth)
                                                    .header("Idempotency-Key", "k4")
                                                    .contentType(MediaType.APPLICATION_JSON)
                                                    .content(
                                                            """
                                                            {
                                                              "name": "Dept MD",
                                                              "description": "D",
                                                              "guide": "G",
                                                              "visibility_scope": "department",
                                                              "owner_department_id": "dept_1"
                                                            }
                                                            """))
                                    .andExpect(status().isCreated())
                                    .andReturn()
                                    .getResponse()
                                    .getContentAsString();
                    JsonNode adminMdNode = JacksonConfig.sharedJsonMapper().readTree(adminMdJson);
                    String adminMdId = adminMdNode.get("id").asText();
                    String adminMdVerId = adminMdNode.get("current_version_id").asText();

                    ctx.mockMvc()
                            .perform(
                                    get("/api/v1/admin/skills/" + adminMdId)
                                            .requestAttr(
                                                    AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, auth))
                            .andExpect(status().isOk());
                    ctx.mockMvc()
                            .perform(
                                    post("/api/v1/admin/skills/" + adminMdId + "/versions/markdown")
                                            .requestAttr(
                                                    AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, auth)
                                            .header("Idempotency-Key", "k6")
                                            .contentType(MediaType.APPLICATION_JSON)
                                            .content(
                                                    "{\"name\":\"N2\",\"description\":\"D2\",\"guide\":\"G2\",\"expected_version\":1}"))
                            .andExpect(status().isCreated());
                    ctx.mockMvc()
                            .perform(
                                    get("/api/v1/admin/skills/" + adminMdId + "/versions")
                                            .requestAttr(
                                                    AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, auth))
                            .andExpect(status().isOk())
                            .andExpect(jsonPath("$.total").value(2));
                    ctx.mockMvc()
                            .perform(
                                    get(
                                                    "/api/v1/admin/skills/"
                                                            + adminMdId
                                                            + "/versions/"
                                                            + adminMdVerId)
                                            .requestAttr(
                                                    AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, auth))
                            .andExpect(status().isOk())
                            .andExpect(jsonPath("$.id").value(adminMdVerId));
                    ctx.mockMvc()
                            .perform(
                                    patch("/api/v1/admin/skills/" + adminMdId)
                                            .requestAttr(
                                                    AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, auth)
                                            .contentType(MediaType.APPLICATION_JSON)
                                            .content(
                                                    """
                                                    {
                                                      "expected_version": 2,
                                                      "current_version_id": "%s",
                                                      "enabled": true,
                                                      "script_requires_approval": false,
                                                      "starter_prompt": "Start"
                                                    }
                                                    """
                                                            .formatted(adminMdVerId)))
                            .andExpect(status().isOk())
                            .andExpect(jsonPath("$.starter_prompt").value("Start"));
                    assertThat(ctx.skillMapper().selectById(adminMdId).getStarterPrompt())
                            .isEqualTo("Start");

                    // 省略 starter_prompt 时保留原值
                    ctx.mockMvc()
                            .perform(
                                    patch("/api/v1/admin/skills/" + adminMdId)
                                            .requestAttr(
                                                    AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, auth)
                                            .contentType(MediaType.APPLICATION_JSON)
                                            .content(
                                                    """
                                                    {
                                                      "expected_version": 3,
                                                      "current_version_id": "%s",
                                                      "enabled": true,
                                                      "script_requires_approval": false
                                                    }
                                                    """
                                                            .formatted(adminMdVerId)))
                            .andExpect(status().isOk())
                            .andExpect(jsonPath("$.starter_prompt").value("Start"));

                    // 显式提交 starter_prompt: null（前端清空语义）时清空并持久化 NULL
                    ctx.mockMvc()
                            .perform(
                                    patch("/api/v1/admin/skills/" + adminMdId)
                                            .requestAttr(
                                                    AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, auth)
                                            .contentType(MediaType.APPLICATION_JSON)
                                            .content(
                                                    """
                                                    {
                                                      "expected_version": 4,
                                                      "current_version_id": "%s",
                                                      "enabled": true,
                                                      "script_requires_approval": false,
                                                      "starter_prompt": null
                                                    }
                                                    """
                                                            .formatted(adminMdVerId)))
                            .andExpect(status().isOk())
                            .andExpect(jsonPath("$.starter_prompt").doesNotExist());
                    assertThat(ctx.skillMapper().selectById(adminMdId).getStarterPrompt())
                            .isNull();

                    // 格式错误的 visibility_grants 应沿 Jackson 反序列化异常路径返回标准 422 request_invalid
                    ctx.mockMvc()
                            .perform(
                                    patch("/api/v1/admin/skills/" + adminMdId)
                                            .requestAttr(
                                                    AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, auth)
                                            .contentType(MediaType.APPLICATION_JSON)
                                            .content(
                                                    """
                                                    {
                                                      "expected_version": 5,
                                                      "current_version_id": "%s",
                                                      "enabled": true,
                                                      "script_requires_approval": false,
                                                      "visibility_grants": {}
                                                    }
                                                    """
                                                            .formatted(adminMdVerId)))
                            .andExpect(status().isUnprocessableEntity())
                            .andExpect(jsonPath("$.detail").value("request_invalid"));

                    ctx.mockMvc()
                            .perform(
                                    delete("/api/v1/admin/skills/" + adminMdId)
                                            .param("expected_version", "5")
                                            .requestAttr(
                                                    AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, auth))
                            .andExpect(status().isNoContent());

                    // 20-21. 执行记录与流式日志排查端点
                    SkillEntity pkgEntity = ctx.skillMapper().selectById(pkgId);
                    SkillVersionEntity pkgVer = ctx.versionMapper().selectById(pkgVerId);
                    ctx.scriptExecutor()
                            .executeScript(
                                    "run_1",
                                    "sess_1",
                                    "call_1",
                                    pkgEntity,
                                    pkgVer,
                                    "scripts/echo.sh",
                                    Map.of(),
                                    List.of(),
                                    "u1");

                    ctx.mockMvc()
                            .perform(
                                    get("/api/v1/admin/skill-executions/call_1")
                                            .requestAttr(
                                                    AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, auth))
                            .andExpect(status().isOk())
                            .andExpect(jsonPath("$.status").value("succeeded"));

                    MvcResult logResult =
                            ctx.mockMvc()
                                    .perform(
                                            get("/api/v1/admin/skill-executions/call_1/log")
                                                    .requestAttr(
                                                            AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR,
                                                            auth))
                                    .andExpect(status().isOk())
                                    .andReturn();
                    assertThat(logResult.getResponse().getContentAsString())
                            .contains("controller_log_ok");
                });
    }
}
